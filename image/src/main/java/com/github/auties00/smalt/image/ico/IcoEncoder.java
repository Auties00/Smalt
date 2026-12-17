package com.github.auties00.smalt.image.ico;

import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.image.ImageEncoderOptions;
import com.github.auties00.smalt.image.PageWriter;
import com.github.auties00.smalt.image.Picture;
import com.github.auties00.smalt.image.RgbaPicture;
import com.github.auties00.smalt.image.ops.ImageOps;
import com.github.auties00.smalt.image.ops.QuantizeOptions;
import com.github.auties00.smalt.image.ops.ResizeFilter;
import com.github.auties00.smalt.image.png.PngEncoder;
import com.github.auties00.smalt.image.png.PngEncoderOptions;
import com.github.auties00.smalt.internal.io.ByteArrays;
import com.github.auties00.smalt.internal.io.Output;
import com.github.auties00.smalt.internal.provider.image.IcoPageWriter;
import com.github.auties00.smalt.internal.quantize.PictureQuantizer;
import com.github.auties00.smalt.internal.task.ParallelBands;
import com.github.auties00.smalt.io.MediaSink;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * Encodes pictures as Windows icon (ICO) or cursor (CUR) files.
 *
 * <p>Each entry is stored as a 32-bit BGRA bitmap, whose AND mask marks the fully transparent
 * pixels for readers that ignore alpha, a 24-bit or color-mapped bitmap whose AND mask carries the
 * transparency, or a PNG file, as {@link IcoEncoderOptions#encoding()} selects.
 * A single picture becomes one entry of its own size, or, with
 * {@link IcoEncoderOptions#sizes()}, one square entry per size: the picture is scaled to
 * fit the square (area averaging when shrinking, bicubic when enlarging) and centered on a
 * transparent background. A list of pictures becomes one entry per picture. An entry is at most
 * 256 by 256 pixels, as the directory cannot describe more. With a hotspot the file is a cursor,
 * and the hotspot is scaled and offset with the picture into every entry;
 * {@link #encodeCursor(List, List, IcoEncoderOptions)} gives each entry of a cursor its own hotspot, and
 * {@link #openPageWriter(IcoEncoderOptions, MediaSink)} writes icons and cursors page by page.
 *
 * <p>This class is thread-safe.
 */
public final class IcoEncoder {
    /**
     * Prevents instantiation.
     */
    private IcoEncoder() {
        throw new AssertionError();
    }

    /**
     * Encodes a picture as a one-entry icon with the {@link IcoEncoderOptions#defaults()}.
     *
     * @param picture the picture, at most 256 by 256 pixels
     * @return the complete file
     * @throws IllegalArgumentException if the picture is larger than 256 by 256 pixels
     * @throws MediaException.Unsupported if the picture holds ink separations
     * @throws MediaException.CapacityExceeded if the RGBA form of a picture does not fit one Java array
     * @throws InterruptedException if the thread is interrupted
     * @see #encode(Picture, IcoEncoderOptions)
     */
    public static byte[] encode(Picture picture) throws MediaException.Unsupported, MediaException.CapacityExceeded,
            InterruptedException {
        return encode(picture, IcoEncoderOptions.defaults());
    }

    /**
     * Encodes a picture as an icon or cursor.
     *
     * @param picture the picture; at most 256 by 256 pixels unless the options set sizes
     * @param options the entry encoding, the entry sizes and the cursor hotspot
     * @return the complete file
     * @throws IllegalArgumentException if an entry would be larger than 256 by 256 pixels
     * @throws MediaException.Unsupported if the picture holds ink separations
     * @throws MediaException.CapacityExceeded if the RGBA form of a picture does not fit one Java array
     * @throws InterruptedException if the thread is interrupted
     */
    public static byte[] encode(Picture picture, IcoEncoderOptions options)
            throws MediaException.Unsupported, MediaException.CapacityExceeded, InterruptedException {
        return toBytes(entries(picture, options), options.isCursor(), options);
    }

    /**
     * Encodes a picture as an icon or cursor and writes it to a sink.
     *
     * <p>The bytes written are those {@link #encode(Picture, IcoEncoderOptions)} returns.
     *
     * @param picture the picture; at most 256 by 256 pixels unless the options set sizes
     * @param options the entry encoding, the entry sizes and the cursor hotspot
     * @param sink the output, written from its position; not closed
     * @throws IllegalArgumentException if an entry would be larger than 256 by 256 pixels
     * @throws IOException if writing the sink fails
     * @throws MediaException.Unsupported if the picture holds ink separations
     * @throws MediaException.CapacityExceeded if the RGBA form of a picture does not fit one Java array
     * @throws InterruptedException if the thread is interrupted while it waits for the sink
     */
    public static void encode(Picture picture, IcoEncoderOptions options, MediaSink sink)
            throws IOException, MediaException.Unsupported, MediaException.CapacityExceeded, InterruptedException {
        Objects.requireNonNull(sink, "sink");
        write(entries(picture, options), options.isCursor(), options, Output.of(sink));
    }

    /**
     * Returns the entries of a picture: the picture, or its scaled copies at the sizes of the options.
     *
     * @param picture the picture to encode
     * @param options the entry sizes and the cursor hotspot
     * @return the entries
     */
    private static List<Entry> entries(Picture picture, IcoEncoderOptions options)
            throws MediaException.Unsupported, MediaException.CapacityExceeded {
        Objects.requireNonNull(picture, "picture");
        Objects.requireNonNull(options, "options");
        var rgba = ImageOps.toRgba(picture);
        var sizes = options.sizes();
        var entries = new ArrayList<Entry>();
        if (sizes.length == 0) {
            entries.add(new Entry(rgba, options.hotspot().orElse(null)));
        } else {
            for (var size : sizes) {
                entries.add(scaled(rgba, size, options.hotspot().orElse(null)));
            }
        }
        return entries;
    }

    /**
     * Encodes pictures as a multi-entry icon or cursor.
     *
     * @param pictures the pictures, one entry each, each at most 256 by 256 pixels
     * @param options the entry encoding and the cursor hotspot; the sizes must be empty
     * @return the complete file
     * @throws NullPointerException if a picture is {@code null}
     * @throws IllegalArgumentException if {@code pictures} is empty, a picture is larger than 256
     * by 256 pixels, or the options set sizes
     * @throws MediaException.Unsupported if the picture holds ink separations
     * @throws MediaException.CapacityExceeded if the RGBA form of a picture does not fit one Java array
     * @throws InterruptedException if the thread is interrupted
     */
    public static byte[] encode(List<? extends Picture> pictures, IcoEncoderOptions options)
            throws MediaException.Unsupported, MediaException.CapacityExceeded, InterruptedException {
        return toBytes(entries(pictures, options), options.isCursor(), options);
    }

    /**
     * Encodes pictures as a multi-entry icon or cursor and writes it to a sink.
     *
     * <p>A cursor's hotspot applies to every entry as given.
     *
     * @param pictures the pictures, one entry each, each at most 256 by 256 pixels
     * @param options the entry encoding and the cursor hotspot; the sizes must be empty
     * @param sink the output, written from its position; not closed
     * @throws NullPointerException if a picture is {@code null}
     * @throws IllegalArgumentException if {@code pictures} is empty, a picture is larger than 256
     * by 256 pixels, or the options set sizes
     * @throws IOException if writing the sink fails
     * @throws MediaException.Unsupported if the picture holds ink separations
     * @throws MediaException.CapacityExceeded if the RGBA form of a picture does not fit one Java array
     * @throws InterruptedException if the thread is interrupted while it waits for the sink
     */
    public static void encode(List<? extends Picture> pictures, IcoEncoderOptions options, MediaSink sink)
            throws IOException, MediaException.Unsupported, MediaException.CapacityExceeded, InterruptedException {
        Objects.requireNonNull(sink, "sink");
        write(entries(pictures, options), options.isCursor(), options, Output.of(sink));
    }

    /**
     * Returns the entries of pictures, one each.
     *
     * @param pictures the pictures to encode, one per entry
     * @param options the cursor hotspot; the sizes must be empty
     * @return the entries
     */
    private static List<Entry> entries(List<? extends Picture> pictures, IcoEncoderOptions options)
            throws MediaException.Unsupported, MediaException.CapacityExceeded {
        Objects.requireNonNull(pictures, "pictures");
        Objects.requireNonNull(options, "options");
        if (pictures.isEmpty()) {
            throw new IllegalArgumentException("an icon file needs at least one entry");
        }
        if (options.sizes().length > 0) {
            throw new IllegalArgumentException("sizes apply to a single picture, not to a list");
        }
        var entries = new ArrayList<Entry>();
        for (var picture : pictures) {
            entries.add(new Entry(ImageOps.toRgba(Objects.requireNonNull(picture, "picture")), options.hotspot().orElse(null)));
        }
        return entries;
    }

    /**
     * Encodes pictures as a multi-entry cursor whose entries have hotspots of their own.
     *
     * @param pictures the pictures, one entry each, each at most 256 by 256 pixels
     * @param hotspots the hotspot of each entry, in the coordinates of its picture
     * @param options the entry encoding; the sizes must be empty and the hotspot is ignored
     * @return the complete file
     * @throws NullPointerException if a picture or a hotspot is {@code null}
     * @throws IllegalArgumentException if {@code pictures} is empty, the lists differ in size, a picture is
     * larger than 256 by 256 pixels, a hotspot coordinate is negative, or the options set sizes
     * @throws MediaException.Unsupported if the picture holds ink separations
     * @throws MediaException.CapacityExceeded if the RGBA form of a picture does not fit one Java array
     * @throws InterruptedException if the thread is interrupted
     */
    public static byte[] encodeCursor(List<? extends Picture> pictures, List<IcoEntry.Hotspot> hotspots,
                                      IcoEncoderOptions options)
            throws MediaException.Unsupported, MediaException.CapacityExceeded, InterruptedException {
        return toBytes(cursorEntries(pictures, hotspots, options), true, options);
    }

    /**
     * Encodes pictures as a multi-entry cursor whose entries have hotspots of their own and writes it to a sink.
     *
     * <p>A hotspot outside its picture is moved to the nearest pixel.
     *
     * @param pictures the pictures, one entry each, each at most 256 by 256 pixels
     * @param hotspots the hotspot of each entry, in the coordinates of its picture
     * @param options the entry encoding; the sizes must be empty and the hotspot is ignored
     * @param sink the output, written from its position; not closed
     * @throws NullPointerException if a picture or a hotspot is {@code null}
     * @throws IllegalArgumentException if {@code pictures} is empty, the lists differ in size, a picture is
     * larger than 256 by 256 pixels, a hotspot coordinate is negative, or the options set sizes
     * @throws IOException if writing the sink fails
     * @throws MediaException.Unsupported if the picture holds ink separations
     * @throws MediaException.CapacityExceeded if the RGBA form of a picture does not fit one Java array
     * @throws InterruptedException if the thread is interrupted while it waits for the sink
     */
    public static void encodeCursor(List<? extends Picture> pictures, List<IcoEntry.Hotspot> hotspots,
                                    IcoEncoderOptions options, MediaSink sink)
            throws IOException, MediaException.Unsupported, MediaException.CapacityExceeded, InterruptedException {
        Objects.requireNonNull(sink, "sink");
        write(cursorEntries(pictures, hotspots, options), true, options, Output.of(sink));
    }

    /**
     * Returns the entries of the pictures of a cursor, with their hotspots.
     *
     * @param pictures the pictures to encode, one per entry
     * @param hotspots the hotspot of each picture
     * @param options the entry encoding; the sizes must be empty
     * @return the entries
     */
    private static List<Entry> cursorEntries(List<? extends Picture> pictures, List<IcoEntry.Hotspot> hotspots,
                                             IcoEncoderOptions options)
            throws MediaException.Unsupported, MediaException.CapacityExceeded {
        Objects.requireNonNull(pictures, "pictures");
        Objects.requireNonNull(hotspots, "hotspots");
        Objects.requireNonNull(options, "options");
        if (pictures.isEmpty()) {
            throw new IllegalArgumentException("a cursor file needs at least one entry");
        }
        if (pictures.size() != hotspots.size()) {
            throw new IllegalArgumentException(pictures.size() + " pictures but " + hotspots.size() + " hotspots");
        }
        if (options.sizes().length > 0) {
            throw new IllegalArgumentException("sizes apply to a single picture, not to a list");
        }
        var entries = new ArrayList<Entry>();
        for (var index = 0; index < pictures.size(); index++) {
            var hotspot = Objects.requireNonNull(hotspots.get(index), "hotspot");
            if (hotspot.x() < 0 || hotspot.y() < 0) {
                throw new IllegalArgumentException("negative hotspot " + hotspot.x() + "," + hotspot.y());
            }
            entries.add(new Entry(ImageOps.toRgba(Objects.requireNonNull(pictures.get(index), "picture")),
                    hotspot));
        }
        return entries;
    }

    /**
     * Opens a writer of an icon or cursor, one entry per page.
     *
     * <p>Each page is stored as {@link IcoEncoderOptions#encoding()} selects; with a hotspot the file is a cursor
     * and every entry has that hotspot, moved to the nearest pixel of an entry it lies outside. A page larger than
     * 256 pixels on a side is scaled into a 256-pixel square entry. The pictures are written as they are; a
     * {@link com.github.auties00.smalt.image.DecodedImage DecodedImage} page is converted to sRGB through its color
     * profile and turned upright by its orientation. The entries are kept until {@link PageWriter#finish()} writes
     * the whole file.
     *
     * @param options the entry encoding and the cursor hotspot; the sizes must be empty
     * @param sink the output, written from its position; not closed
     * @return the page writer
     * @throws IllegalArgumentException if the options set sizes
     */
    public static PageWriter openPageWriter(IcoEncoderOptions options, MediaSink sink) {
        Objects.requireNonNull(options, "options");
        Objects.requireNonNull(sink, "sink");
        if (options.sizes().length > 0) {
            throw new IllegalArgumentException("sizes apply to a single picture, not to pages");
        }
        return new IcoPageWriter(sink, ImageEncoderOptions.defaults(), options);
    }

    /**
     * Holds one entry to write.
     *
     * @param picture the pixels, at most 256 by 256
     * @param hotspot the cursor hotspot in the entry, or {@code null} for an icon
     */
    private record Entry(RgbaPicture picture, IcoEntry.Hotspot hotspot) {
    }

    /**
     * Scales a picture into a square entry.
     *
     * @param picture the source pixels
     * @param size the side of the entry in pixels
     * @param hotspot the hotspot in the source pixels, or {@code null}
     * @return the entry, with the hotspot moved into it
     */
    private static Entry scaled(RgbaPicture picture, int size, IcoEntry.Hotspot hotspot)
            throws MediaException.Unsupported, MediaException.CapacityExceeded {
        var width = picture.width();
        var height = picture.height();
        var scale = Math.min((double) size / width, (double) size / height);
        var filter = scale < 1 ? ResizeFilter.AREA : ResizeFilter.BICUBIC;
        RgbaPicture fitted;
        try {
            fitted = width == size && height == size ? picture
                    : (RgbaPicture) ImageOps.fitInto(picture, size, size, filter, 0);
        } catch (MediaException.LimitExceeded exception) {
            throw new AssertionError("an icon of at most 256 pixels a side is within the default limits", exception);
        }
        IcoEntry.Hotspot moved = null;
        if (hotspot != null) {
            var w = Math.max(1, (int) Math.round(width * scale));
            var h = Math.max(1, (int) Math.round(height * scale));
            var x = (int) Math.min(size - 1, Math.round(hotspot.x() * scale) + (size - w) / 2);
            var y = (int) Math.min(size - 1, Math.round(hotspot.y() * scale) + (size - h) / 2);
            moved = new IcoEntry.Hotspot(Math.max(0, x), Math.max(0, y));
        }
        return new Entry(fitted, moved);
    }

    /**
     * Writes the directory and the entries.
     *
     * @param entries the entries, in directory order
     * @param cursor whether the file is a cursor
     * @param options the entry encoding
     * @param sink the output
     * @throws IllegalArgumentException if an entry is larger than 256 by 256 pixels or there are
     * more than 65535 entries
     * @throws X if writing the output fails
     * @throws MediaException.Unsupported if the input uses a feature that is not supported
     * @throws MediaException.CapacityExceeded if the output exceeds what its format can represent
     * @throws Y if the thread is interrupted while it waits for the output
     * @throws InterruptedException if the thread is interrupted
     */
    private static <X extends Exception, Y extends Exception> void write(List<Entry> entries, boolean cursor,
                                                                         IcoEncoderOptions options, Output<X, Y> sink)
            throws X, MediaException.Unsupported, MediaException.CapacityExceeded, Y, InterruptedException {
        if (entries.size() > 0xFFFF) {
            throw new IllegalArgumentException("an icon file holds at most 65535 entries");
        }
        var images = new ArrayList<byte[]>(entries.size());
        var depths = new int[entries.size()];
        for (var index = 0; index < entries.size(); index++) {
            ParallelBands.checkStop();
            var entry = entries.get(index);
            var picture = entry.picture();
            if (picture.width() > 256 || picture.height() > 256) {
                throw new IllegalArgumentException("icon entries are at most 256x256 pixels, not "
                        + picture.width() + "x" + picture.height());
            }
            var encoding = options.encoding() == IcoEncoderOptions.Encoding.AUTO
                    ? picture.width() >= 256 || picture.height() >= 256 ? IcoEncoderOptions.Encoding.PNG
                    : IcoEncoderOptions.Encoding.BMP
                    : options.encoding();
            depths[index] = 32;
            images.add(switch (encoding) {
                case PNG -> png(picture);
                case BMP_24 -> {
                    depths[index] = 24;
                    yield bitmap24(picture);
                }
                case BMP_PALETTE -> {
                    var quantized = PictureQuantizer.quantize(picture, QuantizeOptions.defaults());
                    var colors = quantized.palette().length;
                    depths[index] = colors <= 2 ? 1 : colors <= 16 ? 4 : 8;
                    yield indexed(quantized, depths[index]);
                }
                default -> bitmap(picture);
            });
        }
        var header = new byte[6 + 16 * entries.size()];
        ByteArrays.put16le(header, 2, cursor ? 2 : 1);
        ByteArrays.put16le(header, 4, entries.size());
        var offset = (long) header.length;
        for (var i = 0; i < entries.size(); i++) {
            var entry = entries.get(i);
            var picture = entry.picture();
            var at = 6 + 16 * i;
            header[at] = (byte) (picture.width() == 256 ? 0 : picture.width());
            header[at + 1] = (byte) (picture.height() == 256 ? 0 : picture.height());
            header[at + 2] = (byte) (depths[i] < 8 ? 1 << depths[i] : 0);
            if (cursor && entry.hotspot() != null) {
                ByteArrays.put16le(header, at + 4, Math.min(picture.width() - 1, entry.hotspot().x()));
                ByteArrays.put16le(header, at + 6, Math.min(picture.height() - 1, entry.hotspot().y()));
            } else {
                ByteArrays.put16le(header, at + 4, 1);
                ByteArrays.put16le(header, at + 6, depths[i]);
            }
            ByteArrays.put32le(header, at + 8, images.get(i).length);
            ByteArrays.put32le(header, at + 12, offset);
            offset += images.get(i).length;
        }
        sink.write(header, 0, header.length);
        for (var image : images) {
            sink.write(image, 0, image.length);
        }
    }

    /**
     * Writes entries as a file in memory.
     *
     * @param entries the entries, in directory order
     * @param cursor whether the file is a cursor
     * @param options the entry encoding
     * @return the file
     */
    private static byte[] toBytes(List<Entry> entries, boolean cursor, IcoEncoderOptions options)
            throws MediaException.Unsupported, MediaException.CapacityExceeded, InterruptedException {
        var sink = MediaSink.memory();
        write(entries, cursor, options, Output.of(sink));
        return sink.toByteArray();
    }

    /**
     * Encodes an entry as a PNG datastream.
     *
     * @param picture the pixels, at most 256 by 256
     * @return the datastream
     */
    private static byte[] png(RgbaPicture picture) throws MediaException.CapacityExceeded, InterruptedException {
        try {
            return PngEncoder.encode(picture, PngEncoderOptions.defaults());
        } catch (MediaException.Unsupported | MediaException.LimitExceeded exception) {
            throw new AssertionError("an RGBA picture without a color profile is written to PNG as it is", exception);
        }
    }

    /**
     * Writes the 40-byte header of a bitmap entry, whose height counts the color rows and the mask.
     *
     * @param data the entry
     * @param width the width in pixels
     * @param height the height in pixels
     * @param depth the bits per pixel
     * @param colors the number of color table entries, or 0
     * @param imageSize the size of the color rows and the mask
     */
    private static void bitmapHeader(byte[] data, int width, int height, int depth, int colors, long imageSize) {
        ByteArrays.put32le(data, 0, 40);
        ByteArrays.put32le(data, 4, width);
        ByteArrays.put32le(data, 8, height * 2L);
        ByteArrays.put16le(data, 12, 1);
        ByteArrays.put16le(data, 14, depth);
        ByteArrays.put32le(data, 20, imageSize);
        ByteArrays.put32le(data, 32, colors);
    }

    /**
     * Encodes an entry as a 24-bit bitmap whose AND mask marks the pixels of alpha below 128.
     *
     * @param picture the pixels
     * @return the bitmap header and data
     */
    private static byte[] bitmap24(RgbaPicture picture) {
        var width = picture.width();
        var height = picture.height();
        var maskRow = ((width + 31) / 32) * 4;
        var colorRow = (width * 3 + 3) & ~3;
        var xorSize = colorRow * height;
        var data = new byte[40 + xorSize + maskRow * height];
        bitmapHeader(data, width, height, 24, 0, xorSize + (long) maskRow * height);
        var pixels = picture.pixels();
        var stride = picture.stride();
        var opaque = !picture.hasAlpha();
        for (var row = 0; row < height; row++) {
            var y = height - 1 - row;
            var out = 40 + row * colorRow;
            var mask = 40 + xorSize + row * maskRow;
            for (var x = 0; x < width; x++, out += 3) {
                var at = y * stride + x * 4;
                if (!opaque && (pixels[at + 3] & 0xFF) < 128) {
                    data[mask + (x >>> 3)] |= (byte) (0x80 >>> (x & 7));
                    continue;
                }
                data[out] = pixels[at + 2];
                data[out + 1] = pixels[at + 1];
                data[out + 2] = pixels[at];
            }
        }
        return data;
    }

    /**
     * Encodes an entry as a bitmap of palette indices whose AND mask marks the transparent entry's pixels.
     *
     * @param quantized the palette and indices
     * @param depth the bits per index: 1, 4 or 8
     * @return the bitmap header, color table and data
     */
    private static byte[] indexed(PictureQuantizer.Indexed quantized, int depth) {
        var width = quantized.width();
        var height = quantized.height();
        var palette = quantized.palette();
        var transparent = quantized.transparentIndex();
        var indices = quantized.indices();
        var maskRow = ((width + 31) / 32) * 4;
        var colorRow = ((width * depth + 31) / 32) * 4;
        var table = 4 * palette.length;
        var xorSize = colorRow * height;
        var data = new byte[40 + table + xorSize + maskRow * height];
        bitmapHeader(data, width, height, depth, palette.length, xorSize + (long) maskRow * height);
        for (var index = 0; index < palette.length; index++) {
            var color = index == transparent ? 0 : palette[index];
            data[40 + 4 * index] = (byte) color;
            data[40 + 4 * index + 1] = (byte) (color >>> 8);
            data[40 + 4 * index + 2] = (byte) (color >>> 16);
        }
        var perByte = 8 / depth;
        for (var row = 0; row < height; row++) {
            var y = height - 1 - row;
            var out = 40 + table + row * colorRow;
            var mask = 40 + table + xorSize + row * maskRow;
            for (var x = 0; x < width; x++) {
                var value = indices[y * width + x] & 0xFF;
                if (value == transparent) {
                    data[mask + (x >>> 3)] |= (byte) (0x80 >>> (x & 7));
                }
                var shift = 8 - depth * (x % perByte + 1);
                data[out + x / perByte] |= (byte) (value << shift);
            }
        }
        return data;
    }

    /**
     * Encodes an entry as a 32-bit bitmap with an AND mask.
     *
     * @param picture the pixels
     * @return the bitmap header and data
     */
    private static byte[] bitmap(RgbaPicture picture) {
        var width = picture.width();
        var height = picture.height();
        var maskRow = ((width + 31) / 32) * 4;
        var xorSize = width * 4 * height;
        var data = new byte[40 + xorSize + maskRow * height];
        bitmapHeader(data, width, height, 32, 0, xorSize + (long) maskRow * height);
        var pixels = picture.pixels();
        var stride = picture.stride();
        var opaque = !picture.hasAlpha();
        for (var row = 0; row < height; row++) {
            var y = height - 1 - row;
            var out = 40 + row * width * 4;
            var mask = 40 + xorSize + row * maskRow;
            for (var x = 0; x < width; x++) {
                var at = y * stride + x * 4;
                var alpha = opaque ? (byte) 0xFF : pixels[at + 3];
                data[out] = pixels[at + 2];
                data[out + 1] = pixels[at + 1];
                data[out + 2] = pixels[at];
                data[out + 3] = alpha;
                out += 4;
                if (alpha == 0) {
                    data[mask + (x >>> 3)] |= (byte) (0x80 >>> (x & 7));
                }
            }
        }
        return data;
    }
}
