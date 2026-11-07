package com.github.auties00.smalt.image.tiff;

/**
 * Enumerates the TIFF compression schemes, as the {@code Compression} tag (259) names them.
 *
 * <p>{@link TiffDecoder} decodes every scheme but {@link #OTHER} ({@link #OLD_JPEG} when its stream
 * or tables can be read); {@link TiffEncoder} writes {@link #NONE}, {@link #PACKBITS}, {@link #LZW},
 * {@link #DEFLATE} and {@link #JPEG}. A page of any other scheme is rejected as unsupported.
 *
 * <p>Constants may be added in minor releases, so a {@code switch} over this type needs a
 * {@code default} branch.
 */
public enum TiffCompression {
    /**
     * No compression (code 1).
     */
    NONE(1),

    /**
     * Lempel-Ziv-Welch (code 5).
     */
    LZW(5),

    /**
     * Old-style JPEG, TIFF 6.0 section 22 (code 6).
     */
    OLD_JPEG(6),

    /**
     * JPEG as TIFF Technical Note 2 defines it (code 7).
     */
    JPEG(7),

    /**
     * Deflate (zlib), code 8, or the older code 32946, which decodes the same.
     */
    DEFLATE(8),

    /**
     * PackBits run lengths (code 32773).
     */
    PACKBITS(32773),

    /**
     * A scheme this enumeration does not name.
     */
    OTHER(-1);

    /**
     * The value of the {@code Compression} tag.
     */
    private final int code;

    /**
     * Constructs a constant.
     *
     * @param code the tag value
     */
    TiffCompression(int code) {
        this.code = code;
    }

    /**
     * Returns the value of the {@code Compression} tag for this scheme.
     *
     * @return the tag value, or {@code -1} for {@link #OTHER}
     */
    public int code() {
        return code;
    }

    /**
     * Returns the scheme of a {@code Compression} tag value.
     *
     * @param code the tag value
     * @return the scheme, {@link #OTHER} when unknown
     */
    public static TiffCompression of(int code) {
        if (code == 32946) {
            return DEFLATE;
        }
        for (var value : values()) {
            if (value.code == code) {
                return value;
            }
        }
        return OTHER;
    }
}
