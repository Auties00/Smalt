package com.github.auties00.smalt.container.internal;

import com.github.auties00.smalt.internal.subtitle.bitmap.Palettes;

import java.nio.charset.StandardCharsets;
import java.util.Locale;

/**
 * Converts the configurations of bitmap subtitle tracks between the forms the codecs define and the forms the
 * containers store.
 */
public final class BitmapTrackConfigs {
    /**
     * The first line of a VobSub index file.
     */
    public static final String VOBSUB_SIGNATURE = "# VobSub index file, v7 (do not modify this line!)";

    private BitmapTrackConfigs() {
        throw new AssertionError();
    }

    /**
     * Converts the Matroska {@code S_DVBSUB} codec private data to a subtitling descriptor entry.
     *
     * @param codecPrivate the composition page, ancillary page and subtitling type, five bytes, or {@code null}
     * @param language the ISO 639-2 language of the track, or {@code null}
     * @return the eight-byte descriptor entry, or {@code null} when the codec private data is too short
     */
    public static byte[] dvbFromMatroska(byte[] codecPrivate, String language) {
        if (codecPrivate == null || codecPrivate.length < 4) {
            return null;
        }
        var entry = new byte[8];
        var code = (language == null || language.length() != 3 ? "und" : language).getBytes(StandardCharsets.US_ASCII);
        System.arraycopy(code, 0, entry, 0, 3);
        entry[3] = codecPrivate.length >= 5 ? codecPrivate[4] : 0x10;
        System.arraycopy(codecPrivate, 0, entry, 4, 4);
        return entry;
    }

    /**
     * Writes a VobSub index header.
     *
     * @param width the frame width
     * @param height the frame height
     * @param palette the 16 palette colors as {@code 0xRRGGBB}
     * @return the header in UTF-8, ending with a line feed
     */
    public static byte[] header(int width, int height, int[] palette) {
        var text = new StringBuilder(VOBSUB_SIGNATURE).append('\n')
                .append("size: ").append(width).append('x').append(height).append('\n')
                .append("palette: ");
        for (var index = 0; index < 16; index++) {
            if (index > 0) {
                text.append(", ");
            }
            text.append(String.format(Locale.ROOT, "%06x", palette[index] & 0xFFFFFF));
        }
        text.append('\n');
        return text.toString().getBytes(StandardCharsets.UTF_8);
    }

    /**
     * Converts the decoder specific information of an MP4 {@code mp4s} sample entry with object type {@code 0xE0}
     * to a VobSub index header.
     *
     * @param dsi the 16 palette entries of four bytes each (zero, Y, Cr, Cb), or {@code null}
     * @param width the frame width, or {@code 0} when unknown
     * @param height the frame height, or {@code 0} when unknown
     * @return the header in UTF-8
     */
    public static byte[] vobSubFromMp4(byte[] dsi, int width, int height) {
        var palette = grayPalette();
        if (dsi != null && dsi.length >= 64) {
            for (var index = 0; index < 16; index++) {
                var y = dsi[index * 4 + 1] & 0xFF;
                var cr = dsi[index * 4 + 2] & 0xFF;
                var cb = dsi[index * 4 + 3] & 0xFF;
                palette[index] = Palettes.ycbcr(y, cb, cr, 255, false) >>> 8;
            }
        }
        return header(width > 0 ? width : 720, height > 0 ? height : 480, palette);
    }

    private static int[] grayPalette() {
        var palette = new int[16];
        for (var index = 0; index < 16; index++) {
            palette[index] = index * 0x111111;
        }
        return palette;
    }
}
