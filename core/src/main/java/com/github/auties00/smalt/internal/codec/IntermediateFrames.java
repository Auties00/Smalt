package com.github.auties00.smalt.internal.codec;


/**
 * Reads what the container layer needs from the frames and configurations of the intermediate and image video codecs
 * ({@link com.github.auties00.smalt.track.Codec#PNG}, {@code TIFF}, {@code GIF}, {@code QTRLE}, {@code CFHD} and
 * {@code HAP}): key frames of CineForm and GIF, the HAP sample entry type and the QuickTime Animation depth and
 * color table.
 *
 * <p>Every method treats its input as untrusted and never throws for a short or damaged frame.
 */
public final class IntermediateFrames {
    /**
     * The HAP sample entry type of DXT1 frames ({@code Hap1}).
     */
    public static final int HAP1 = 0x48617031;

    /**
     * The HAP Alpha sample entry type ({@code Hap5}).
     */
    public static final int HAP5 = 0x48617035;

    /**
     * The HAP Q sample entry type ({@code HapY}).
     */
    public static final int HAPY = 0x48617059;

    /**
     * The HAP Q Alpha sample entry type ({@code HapM}).
     */
    public static final int HAPM = 0x4861704D;

    /**
     * The HAP Alpha Only sample entry type ({@code HapA}).
     */
    public static final int HAPA = 0x48617041;

    /**
     * The HAP R sample entry type ({@code Hap7}).
     */
    public static final int HAP7 = 0x48617037;

    /**
     * The HAP HDR sample entry type ({@code HapH}).
     */
    public static final int HAPH = 0x48617048;

    private IntermediateFrames() {
        throw new AssertionError();
    }

    /**
     * Returns whether a type is one of the HAP sample entry types.
     *
     * @param type the type, four ASCII characters packed big-endian
     * @return {@code true} for {@code Hap1}, {@code Hap5}, {@code HapY}, {@code HapM}, {@code HapA}, {@code Hap7} and
     * {@code HapH}
     */
    public static boolean isHapType(int type) {
        return type == HAP1 || type == HAP5 || type == HAPY || type == HAPM || type == HAPA || type == HAP7
                || type == HAPH;
    }

    /**
     * Builds the configuration of a QuickTime Animation track from its sample description.
     *
     * @param depth the description's depth
     * @param colorTable the description's color table (seed, flags, size and entries), or {@code null} when it has
     * none
     * @return the configuration
     */
    public static byte[] qtrleConfig(int depth, byte[] colorTable) {
        var length = colorTable == null ? 0 : colorTable.length;
        var config = new byte[2 + length];
        config[0] = (byte) (depth >>> 8);
        config[1] = (byte) depth;
        if (length > 0) {
            System.arraycopy(colorTable, 0, config, 2, length);
        }
        return config;
    }

    /**
     * Returns the palette of a QuickTime color table.
     *
     * @param table the table (seed, flags, size and 8-byte entries of index, red, green and blue), or {@code null}
     * @return the palette as {@code 0xAARRGGBB} entries, opaque, in table order, or {@code null} when the table is
     * missing or truncated
     */
    public static int[] palette(byte[] table) {
        if (table == null || table.length < 8) {
            return null;
        }
        var count = ((table[6] & 0xFF) << 8 | table[7] & 0xFF) + 1;
        if (count > 256 || table.length < 8 + 8 * count) {
            return null;
        }
        var palette = new int[count];
        for (var i = 0; i < count; i++) {
            var at = 8 + 8 * i;
            palette[i] = 0xFF000000 | (table[at + 2] & 0xFF) << 16 | (table[at + 4] & 0xFF) << 8 | table[at + 6] & 0xFF;
        }
        return palette;
    }
}
