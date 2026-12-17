package com.github.auties00.smalt.container.internal;

import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.internal.io.ByteArrays;
import com.github.auties00.smalt.track.VideoTrack;
import com.github.auties00.smalt.video.RawPixelFormat;
import com.github.auties00.smalt.video.RawVideoFormat;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;

/**
 * Maps the identifiers containers give uncompressed video to {@link RawVideoFormat}s: FourCCs (AVI compression
 * codes, Matroska {@code ColourSpace}), Windows {@code BITMAPINFOHEADER} bitmaps and QuickTime sample entries, and
 * back: {@link #fourCcOf}, {@link #bitmapInfo} and {@link #sampleEntryOf} find the identifier a muxer writes for a
 * format, which reads back as a format of the same frame layout.
 */
public final class RawVideoTags {
    /**
     * The {@code BI_RGB} compression of a {@code BITMAPINFOHEADER}.
     */
    private static final int BI_RGB = 0;

    /**
     * The {@code BI_BITFIELDS} compression of a {@code BITMAPINFOHEADER}.
     */
    private static final int BI_BITFIELDS = 3;

    /**
     * The FourCCs {@link #fourCcOf} writes as a Matroska {@code ColourSpace}: the pixel layouts of
     * {@link #fourCc(String)}; {@code v210}, a codec FourCC rather than a pixel layout, is stored as a
     * {@code BITMAPINFOHEADER} instead.
     */
    private static final List<String> COLOUR_SPACES = List.of("I420", "YV12", "UYVY", "YUY2", "YVYU", "Y800", "NV12",
            "NV21", "Y42B", "Y41B", "444P", "RGBA", "BGRA", "ABGR", "ARGB");

    /**
     * The FourCCs {@link #bitmapInfo} writes as the compression of a {@code BITMAPINFOHEADER}: the registered video
     * FourCCs among the layouts of {@link #fourCc(String)}; 32-bit RGB in another order than blue, green, red, alpha
     * and planar 4:4:4 have none.
     */
    private static final List<String> COMPRESSIONS = List.of("I420", "YV12", "UYVY", "YUY2", "YVYU", "Y800", "NV12",
            "NV21", "Y42B", "Y41B", "RGBA", "v210");

    /**
     * The QuickTime sample entry types other than {@code raw } that {@link #sampleEntryOf} writes, with the depth
     * each declares.
     */
    private static final List<SampleEntryType> SAMPLE_ENTRIES = List.of(new SampleEntryType("2vuy", 24),
            new SampleEntryType("yuvs", 24), new SampleEntryType("24BG", 24), new SampleEntryType("BGRA", 32),
            new SampleEntryType("ABGR", 32), new SampleEntryType("RGBA", 32), new SampleEntryType("L565", 16),
            new SampleEntryType("B565", 16), new SampleEntryType("L555", 16), new SampleEntryType("b16g", 16),
            new SampleEntryType("b48r", 48), new SampleEntryType("b64a", 64), new SampleEntryType("v210", 24),
            new SampleEntryType("AVrp", 32));

    private RawVideoTags() {
        throw new AssertionError();
    }

    /**
     * A QuickTime sample entry of uncompressed video.
     *
     * @param type the sample entry type
     * @param depth the depth the entry declares
     * @param colorTable the color table the entry carries as {@code 0xAARRGGBB} entries, or {@code null} for none
     * (color table identifier {@code -1})
     */
    public record SampleEntryType(String type, int depth, int[] colorTable) {
        /**
         * Constructs an entry without a color table.
         *
         * @param type the sample entry type
         * @param depth the depth the entry declares
         */
        public SampleEntryType(String type, int depth) {
            this(type, depth, null);
        }
    }

    /**
     * Returns whether frames of two formats have the same bytes: equal formats, or formats that differ only in a row
     * alignment that pads no row of a frame of the width differently.
     *
     * @param candidate the format a container identifier reads as, or {@code null}
     * @param format the format of the frames
     * @param width the frame width
     * @return whether a frame of {@code format} is a frame of {@code candidate}
     */
    private static boolean sameLayout(RawVideoFormat candidate, RawVideoFormat format, int width) {
        if (candidate == null) {
            return false;
        }
        if (candidate.equals(format)) {
            return true;
        }
        if (width <= 0 || !candidate.withRowAlignment(format.rowAlignment()).equals(format)) {
            return false;
        }
        for (var plane = 0; plane < format.planes(); plane++) {
            if (candidate.stride(plane, width) != format.stride(plane, width)) {
                return false;
            }
        }
        return true;
    }

    /**
     * Returns the FourCC of a frame layout as the Matroska {@code ColourSpace} of {@code V_UNCOMPRESSED} names it.
     *
     * @param format the format of the frames
     * @param width the frame width
     * @return the FourCC {@link #fourCc(String)} reads as the layout, or {@code null} when none names it
     */
    public static String fourCcOf(RawVideoFormat format, int width) {
        return fourCcOf(COLOUR_SPACES, format, width);
    }

    /**
     * Returns the first FourCC of a list that names a frame layout.
     *
     * @param fourCcs the candidates
     * @param format the format of the frames
     * @param width the frame width
     * @return the FourCC, or {@code null} when none names the layout
     */
    private static String fourCcOf(List<String> fourCcs, RawVideoFormat format, int width) {
        for (var fourCc : fourCcs) {
            if (sameLayout(fourCc(fourCc), format, width)) {
                return fourCc;
            }
        }
        return null;
    }

    /**
     * Builds the {@code BITMAPINFOHEADER} of uncompressed frames, as the AVI stream format and the Matroska
     * {@code V_MS/VFW/FOURCC} codec private store it: a {@code BI_RGB} bitmap (1, 2, 4 and 8-bit palette indices
     * followed by their opaque {@code RGBQUAD} palette, 5-5-5 at 16 bits, blue, green, red at 24 and blue, green,
     * red, alpha at 32, rows padded to 4 bytes, bottom to top with a positive height or top to bottom with a negative
     * one), a {@code BI_BITFIELDS} 5-6-5 bitmap, or, for a planar, semi-planar or packed YUV layout, gray, red,
     * green, blue, alpha or {@code v210}, its FourCC as the compression with a positive height.
     *
     * @param format the format of the frames
     * @param width the frame width, positive
     * @param height the frame height, positive
     * @return the header, which {@link #bitmap(byte[])} reads as the layout, or {@code null} when none stores it
     */
    public static byte[] bitmapInfo(RawVideoFormat format, int width, int height) {
        var pixelFormat = format.pixelFormat();
        var bits = switch (pixelFormat) {
            case PAL1 -> 1;
            case PAL2 -> 2;
            case PAL4 -> 4;
            case PAL8 -> 8;
            case RGB555LE, RGB565LE -> 16;
            case BGR24 -> 24;
            case BGRA -> 32;
            default -> 0;
        };
        var size = (int) Math.min(format.frameSize(width, height), 0xFFFFFFFFL);
        if (bits > 0) {
            var palette = format.palette().orElse(new int[0]);
            var masks = pixelFormat == RawPixelFormat.RGB565LE;
            var out = ByteBuffer.allocate(40 + (masks ? 12 : 0) + 4 * palette.length).order(ByteOrder.LITTLE_ENDIAN);
            out.putInt(40).putInt(width).putInt(format.bottomUp() ? height : -height);
            out.putShort((short) 1).putShort((short) bits).putInt(masks ? BI_BITFIELDS : BI_RGB);
            out.putInt(size).putInt(0).putInt(0).putInt(palette.length).putInt(0);
            if (masks) {
                out.putInt(0xF800).putInt(0x07E0).putInt(0x001F);
            }
            for (var entry : palette) {
                out.put((byte) entry).put((byte) (entry >> 8)).put((byte) (entry >> 16)).put((byte) 0);
            }
            var header = out.array();
            if (sameLayout(bitmap(header), format, width)) {
                return header;
            }
        }
        var fourCc = fourCcOf(COMPRESSIONS, format, width);
        if (fourCc == null) {
            return null;
        }
        var out = ByteBuffer.allocate(40).order(ByteOrder.LITTLE_ENDIAN);
        out.putInt(40).putInt(width).putInt(height).putShort((short) 1)
                .putShort((short) (8L * size / ((long) width * height)))
                .put(fourCc.getBytes(StandardCharsets.ISO_8859_1)).putInt(size);
        return out.array();
    }

    /**
     * Returns the QuickTime sample entry of a frame layout: one of the types {@link #sampleEntry} reads other than
     * {@code raw } and {@code j420} (a planar type of no QuickTime specification), or {@code raw } at a depth of
     * 16, 24 or 32 bits, of gray indices (depth 33, 34, 36 or 40) or of 1, 2, 4 or 8-bit palette indices, without a
     * color table for the default Macintosh table of the depth and with one otherwise.
     *
     * @param format the format of the frames
     * @param width the frame width
     * @return the entry, which {@link #sampleEntry} reads as the layout, or {@code null} when none stores it
     */
    public static SampleEntryType sampleEntryOf(RawVideoFormat format, int width) {
        for (var entry : SAMPLE_ENTRIES) {
            if (sameLayout(sampleEntry(entry.type(), entry.depth(), null), format, width)) {
                return entry;
            }
        }
        for (var depth : new int[]{16, 24, 32, 33, 34, 36, 40}) {
            if (sameLayout(sampleEntry("raw ", depth, null), format, width)) {
                return new SampleEntryType("raw ", depth);
            }
        }
        var bits = format.pixelFormat().indexBits();
        var palette = format.palette().orElse(null);
        if (bits == 0 || palette == null) {
            return null;
        }
        if (sameLayout(sampleEntry("raw ", bits, null), format, width)) {
            return new SampleEntryType("raw ", bits);
        }
        return sameLayout(sampleEntry("raw ", bits, palette), format, width)
                ? new SampleEntryType("raw ", bits, palette) : null;
    }

    /**
     * Returns whether a QuickTime sample entry stores the frames of an uncompressed video track.
     *
     * @param track the uncompressed video track
     * @return {@code false} too when the track has no configuration that names a format
     */
    public static boolean hasSampleEntry(VideoTrack track) {
        var format = formatOf(track);
        return format != null && sampleEntryOf(format, track.width()) != null;
    }

    /**
     * Returns whether a Matroska codec identifier stores the frames of an uncompressed video track: a FourCC, a
     * bitmap header or a QuickTime sample entry other than {@code raw }.
     *
     * @param track the uncompressed video track
     * @return {@code false} too when the track has no configuration that names a format
     */
    public static boolean hasMatroskaCodec(VideoTrack track) {
        var format = formatOf(track);
        if (format == null) {
            return false;
        }
        if (fourCcOf(format, track.width()) != null || bitmapInfo(format, track.width(), track.height()) != null) {
            return true;
        }
        var entry = sampleEntryOf(format, track.width());
        return entry != null && !entry.type().equals("raw ");
    }

    private static RawVideoFormat formatOf(VideoTrack track) {
        var config = track.codecConfig().orElse(null);
        try {
            return config == null ? null : RawVideoFormat.fromCodecConfig(config);
        } catch (MediaException.Malformed | MediaException.Unsupported exception) {
            return null;
        }
    }

    /**
     * Maps the FourCC of a planar or packed YUV or RGB frame layout; frames of these layouts are stored top to
     * bottom with rows one after the other.
     *
     * @param fourCc the four bytes, case-sensitive
     * @return the format, or {@code null} for a FourCC of no uncompressed layout
     */
    public static RawVideoFormat fourCc(String fourCc) {
        var pixelFormat = switch (fourCc) {
            case "I420", "IYUV", "i420" -> RawPixelFormat.YUV420P;
            case "YV12", "yv12" -> RawPixelFormat.YVU420P;
            case "UYVY", "2vuy", "UYNV", "HDYC" -> RawPixelFormat.UYVY422;
            case "YUY2", "YUYV", "YUNV", "V422", "yuvs" -> RawPixelFormat.YUYV422;
            case "YVYU" -> RawPixelFormat.YVYU422;
            case "Y800", "Y8  ", "GREY" -> RawPixelFormat.GRAY;
            case "NV12" -> RawPixelFormat.NV12;
            case "NV21" -> RawPixelFormat.NV21;
            case "Y42B" -> RawPixelFormat.YUV422P;
            case "Y41B" -> RawPixelFormat.YUV411P;
            case "444P" -> RawPixelFormat.YUV444P;
            case "RGBA" -> RawPixelFormat.RGBA;
            case "BGRA" -> RawPixelFormat.BGRA;
            case "ABGR" -> RawPixelFormat.ABGR;
            case "ARGB" -> RawPixelFormat.ARGB;
            case "v210" -> RawPixelFormat.V210;
            default -> null;
        };
        return pixelFormat == null ? null : RawVideoFormat.of(pixelFormat);
    }

    /**
     * Maps a FourCC stored as four bytes.
     *
     * @param data the bytes
     * @param offset the index of the FourCC
     * @return the format, or {@code null}
     */
    public static RawVideoFormat fourCc(byte[] data, int offset) {
        if (offset < 0 || offset + 4 > data.length) {
            return null;
        }
        return fourCc(new String(data, offset, 4, StandardCharsets.ISO_8859_1));
    }

    /**
     * Maps a {@code BITMAPINFOHEADER} of an uncompressed bitmap ({@code BI_RGB} at 1, 2, 4, 8, 16, 24 or 32 bits, or
     * {@code BI_BITFIELDS} at 16 bits with 5-5-5 or 5-6-5 masks) or of a FourCC layout.
     *
     * <p>Bitmaps store their rows bottom to top unless {@code biHeight} is negative, each row padded to a multiple of
     * 4 bytes; 32-bit pixels are blue, green, red, alpha; a bitmap of 8 bits or fewer takes its palette from the
     * {@code RGBQUAD} entries after the header ({@code biClrUsed} of them, or all its indices address when zero),
     * opaque.
     *
     * @param header the header and what follows it
     * @return the format, or {@code null} when the header describes no uncompressed frame
     */
    public static RawVideoFormat bitmap(byte[] header) {
        if (header == null || header.length < 40) {
            return null;
        }
        var headerSize = (int) Math.min(ByteArrays.u32le(header, 0), header.length);
        var height = ByteArrays.i32le(header, 8);
        var bits = ByteArrays.u16le(header, 14);
        var compression = (int) ByteArrays.u32le(header, 16);
        if (compression != BI_RGB && compression != BI_BITFIELDS) {
            return fourCc(header, 16);
        }
        RawPixelFormat pixelFormat;
        if (compression == BI_BITFIELDS) {
            if (bits != 16 || header.length < 52) {
                return null;
            }
            var maskOffset = headerSize >= 52 ? 40 : Math.min(headerSize, header.length - 12);
            var red = ByteArrays.u32le(header, maskOffset);
            var green = ByteArrays.u32le(header, maskOffset + 4);
            var blue = ByteArrays.u32le(header, maskOffset + 8);
            if (red == 0xF800 && green == 0x07E0 && blue == 0x001F) {
                pixelFormat = RawPixelFormat.RGB565LE;
            } else if (red == 0x7C00 && green == 0x03E0 && blue == 0x001F) {
                pixelFormat = RawPixelFormat.RGB555LE;
            } else {
                return null;
            }
        } else {
            pixelFormat = switch (bits) {
                case 1 -> RawPixelFormat.PAL1;
                case 2 -> RawPixelFormat.PAL2;
                case 4 -> RawPixelFormat.PAL4;
                case 8 -> RawPixelFormat.PAL8;
                case 16 -> RawPixelFormat.RGB555LE;
                case 24 -> RawPixelFormat.BGR24;
                case 32 -> RawPixelFormat.BGRA;
                default -> null;
            };
            if (pixelFormat == null) {
                return null;
            }
        }
        var format = RawVideoFormat.of(pixelFormat).withRowAlignment(4).withBottomUp(height > 0);
        var indexBits = pixelFormat.indexBits();
        if (indexBits != 0) {
            var used = (int) Math.min(1 << indexBits, ByteArrays.u32le(header, 32));
            var entries = used == 0 ? 1 << indexBits : used;
            entries = Math.min(entries, (header.length - headerSize) / 4);
            if (entries <= 0) {
                return null;
            }
            var palette = new int[entries];
            for (var i = 0; i < entries; i++) {
                var at = headerSize + 4 * i;
                palette[i] = 0xFF000000 | (header[at + 2] & 0xFF) << 16 | (header[at + 1] & 0xFF) << 8
                        | (header[at] & 0xFF);
            }
            format = format.withPalette(palette);
        }
        return format;
    }

    /**
     * Maps a QuickTime or ISO base media visual sample entry of uncompressed video.
     *
     * <p>A {@code raw } entry is RGB by its depth (16 bits: 5-5-5 big-endian, 24: red, green, blue, 32: alpha, red,
     * green, blue), palette indices at a depth of 1, 2, 4 or 8 bits, or gray at a depth of 33, 34, 36 or 40 (indices
     * of 1, 2, 4 or 8 bits into a ramp from white to black); its rows are padded to a multiple of 2 bytes. Palette
     * indices take the color table the entry carries or, when it has none, the default Macintosh color table of
     * their depth: white and black at 1 bit, white, light gray, dark gray and black at 2 bits, the 16 colors of the
     * Macintosh 4-bit table and the 256 colors of the Macintosh 8-bit system table. The other entries are
     * {@code 2vuy}, {@code yuvs}, {@code 24BG}, {@code BGRA}, {@code ABGR}, {@code RGBA}, {@code L565},
     * {@code B565}, {@code L555}, {@code b16g}, {@code b48r}, {@code b64a}, {@code v210}, {@code AVrp} and
     * {@code j420}, with rows one after the other ({@code v210} and {@code AVrp} rows hold their own padding).
     *
     * @param type the sample entry type
     * @param depth the entry's depth
     * @param colorTable the entry's color table as {@code 0xAARRGGBB} entries, or {@code null} when it has none
     * @return the format, or {@code null} for another entry or an unsupported depth
     */
    public static RawVideoFormat sampleEntry(String type, int depth, int[] colorTable) {
        return switch (type) {
            case "raw " -> {
                var format = switch (depth) {
                    case 16 -> RawVideoFormat.of(RawPixelFormat.RGB555BE);
                    case 24 -> RawVideoFormat.of(RawPixelFormat.RGB24);
                    case 32 -> RawVideoFormat.of(RawPixelFormat.ARGB);
                    case 1, 2, 4, 8 -> {
                        var pixelFormat = indexFormat(depth);
                        var entries = 1 << depth;
                        var palette = colorTable == null || colorTable.length == 0 ? macintoshPalette(depth)
                                : colorTable.length > entries ? Arrays.copyOf(colorTable, entries)
                                : colorTable;
                        yield RawVideoFormat.of(pixelFormat).withPalette(palette);
                    }
                    case 33, 34, 36, 40 -> RawVideoFormat.of(indexFormat(depth - 32))
                            .withPalette(invertedGray(1 << (depth - 32)));
                    default -> null;
                };
                yield format == null ? null : format.withRowAlignment(2);
            }
            case "2vuy" -> RawVideoFormat.of(RawPixelFormat.UYVY422);
            case "yuvs" -> RawVideoFormat.of(RawPixelFormat.YUYV422);
            case "24BG" -> RawVideoFormat.of(RawPixelFormat.BGR24);
            case "BGRA" -> RawVideoFormat.of(RawPixelFormat.BGRA);
            case "ABGR" -> RawVideoFormat.of(RawPixelFormat.ABGR);
            case "RGBA" -> RawVideoFormat.of(RawPixelFormat.RGBA);
            case "L565" -> RawVideoFormat.of(RawPixelFormat.RGB565LE);
            case "B565" -> RawVideoFormat.of(RawPixelFormat.RGB565BE);
            case "L555" -> RawVideoFormat.of(RawPixelFormat.RGB555LE);
            case "b16g" -> RawVideoFormat.of(RawPixelFormat.GRAY, 16).withBigEndian(true);
            case "b48r" -> RawVideoFormat.of(RawPixelFormat.RGB48BE);
            case "b64a" -> RawVideoFormat.of(RawPixelFormat.ARGB64BE);
            case "v210" -> RawVideoFormat.of(RawPixelFormat.V210);
            case "AVrp" -> RawVideoFormat.of(RawPixelFormat.AVRP);
            case "j420" -> RawVideoFormat.of(RawPixelFormat.YUV420P);
            default -> null;
        };
    }

    /**
     * Returns the palette format of an index size.
     *
     * @param bits 1, 2, 4 or 8
     * @return the format
     */
    private static RawPixelFormat indexFormat(int bits) {
        return switch (bits) {
            case 1 -> RawPixelFormat.PAL1;
            case 2 -> RawPixelFormat.PAL2;
            case 4 -> RawPixelFormat.PAL4;
            default -> RawPixelFormat.PAL8;
        };
    }

    /**
     * Returns a QuickTime gray palette: index 0 white, the last index black, the levels evenly spaced.
     *
     * @param entries the number of levels, 2 to 256
     * @return the palette
     */
    public static int[] invertedGray(int entries) {
        var palette = new int[entries];
        for (var i = 0; i < entries; i++) {
            var level = 255 - 255 * i / (entries - 1);
            palette[i] = 0xFF000000 | level << 16 | level << 8 | level;
        }
        return palette;
    }

    /**
     * Returns the default Macintosh color table of a depth.
     *
     * <p>The 8-bit system table is the 6x6x6 cube of the levels {@code FF, CC, 99, 66, 33, 00} without black, red
     * varying slowest, then ramps of red, green, blue and gray through the ten levels {@code EE, DD, BB, AA, 88, 77,
     * 55, 44, 22, 11} that are not cube levels, then black.
     *
     * @param depth 1, 2, 4 or 8
     * @return the opaque palette of {@code 2^depth} entries
     */
    public static int[] macintoshPalette(int depth) {
        return switch (depth) {
            case 1 -> new int[]{0xFFFFFFFF, 0xFF000000};
            case 2 -> new int[]{0xFFFFFFFF, 0xFFACACAC, 0xFF555555, 0xFF000000};
            case 4 -> new int[]{
                    0xFFFFFFFF, 0xFFFCF305, 0xFFFF6402, 0xFFDD0806, 0xFFF20884, 0xFF4600A5, 0xFF0000D4, 0xFF02ABEA,
                    0xFF1FB714, 0xFF006411, 0xFF562C05, 0xFF90713A, 0xFFC0C0C0, 0xFF808080, 0xFF404040, 0xFF000000};
            default -> {
                var palette = new int[256];
                for (var i = 0; i < 215; i++) {
                    var red = 0xFF - 0x33 * (i / 36);
                    var green = 0xFF - 0x33 * (i / 6 % 6);
                    var blue = 0xFF - 0x33 * (i % 6);
                    palette[i] = 0xFF000000 | red << 16 | green << 8 | blue;
                }
                var levels = new int[]{0xEE, 0xDD, 0xBB, 0xAA, 0x88, 0x77, 0x55, 0x44, 0x22, 0x11};
                for (var i = 0; i < 10; i++) {
                    var level = levels[i];
                    palette[215 + i] = 0xFF000000 | level << 16;
                    palette[225 + i] = 0xFF000000 | level << 8;
                    palette[235 + i] = 0xFF000000 | level;
                    palette[245 + i] = 0xFF000000 | level << 16 | level << 8 | level;
                }
                palette[255] = 0xFF000000;
                yield palette;
            }
        };
    }
}
