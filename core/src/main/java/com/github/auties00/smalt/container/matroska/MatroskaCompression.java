package com.github.auties00.smalt.container.matroska;

import java.util.Arrays;
import java.util.HexFormat;
import java.util.Objects;

/**
 * Describes the compression a {@link MatroskaMuxer} applies to the frames of one track, written as a
 * {@code ContentEncoding} of {@code ContentEncodingType} 0 (RFC 9559 section 5.1.4.1.31). Instances are immutable and
 * thread-safe; create them with {@link #zlib()} or {@link #headerStripping(byte[])}.
 *
 * <p>The other algorithms of the registry (bzlib and LZO1X) are not offered: RFC 9559 says a writer should not use
 * them. WebM has no {@code ContentCompression}, so only Matroska output takes a compression.
 */
public final class MatroskaCompression {
    /**
     * Enumerates the compression algorithms a {@link MatroskaCompression} uses.
     */
    public enum Algorithm {
        /**
         * zlib (RFC 1950), {@code ContentCompAlgo} 0: every frame is deflated on its own, so that each block decodes
         * without the others.
         */
        ZLIB(0),

        /**
         * Header stripping, {@code ContentCompAlgo} 3: the bytes every frame starts with are removed from the
         * frames and stored once as {@code ContentCompSettings}.
         */
        HEADER_STRIPPING(3);

        private final int code;

        Algorithm(int code) {
            this.code = code;
        }

        /**
         * {@return the {@code ContentCompAlgo} value}
         */
        public int code() {
            return code;
        }
    }

    /**
     * The compression of {@link #zlib()}.
     */
    private static final MatroskaCompression ZLIB = new MatroskaCompression(Algorithm.ZLIB, new byte[0]);

    private final Algorithm algorithm;
    private final byte[] strippedBytes;

    private MatroskaCompression(Algorithm algorithm, byte[] strippedBytes) {
        this.algorithm = algorithm;
        this.strippedBytes = strippedBytes;
    }

    /**
     * Returns the zlib compression.
     *
     * @return the compression
     */
    public static MatroskaCompression zlib() {
        return ZLIB;
    }

    /**
     * Returns the header stripping of the bytes every frame of the track starts with, such as the sync word of an
     * audio codec's frames. The muxer rejects a frame that does not start with them.
     *
     * @param strippedBytes the bytes, copied; at least one
     * @return the compression
     * @throws IllegalArgumentException if {@code strippedBytes} is empty
     */
    public static MatroskaCompression headerStripping(byte[] strippedBytes) {
        Objects.requireNonNull(strippedBytes, "strippedBytes");
        if (strippedBytes.length == 0) {
            throw new IllegalArgumentException("header stripping needs at least one byte to strip");
        }
        return new MatroskaCompression(Algorithm.HEADER_STRIPPING, strippedBytes.clone());
    }

    /**
     * {@return the algorithm}
     */
    public Algorithm algorithm() {
        return algorithm;
    }

    /**
     * {@return the bytes header stripping removes from every frame, a copy; empty for zlib}
     */
    public byte[] strippedBytes() {
        return strippedBytes.clone();
    }

    /**
     * Returns whether a frame starts with the stripped bytes.
     *
     * @param frame the array holding the frame
     * @param length the size of the frame
     * @return {@code true} when the frame starts with them, always for zlib
     */
    boolean fits(byte[] frame, int length) {
        return length >= strippedBytes.length
                && Arrays.equals(frame, 0, strippedBytes.length, strippedBytes, 0, strippedBytes.length);
    }

    /**
     * Returns the stripped bytes without copying them.
     *
     * @return the bytes
     */
    byte[] settings() {
        return strippedBytes;
    }

    @Override
    public boolean equals(Object other) {
        return other instanceof MatroskaCompression that && algorithm == that.algorithm
                && Arrays.equals(strippedBytes, that.strippedBytes);
    }

    @Override
    public int hashCode() {
        return 31 * algorithm.hashCode() + Arrays.hashCode(strippedBytes);
    }

    @Override
    public String toString() {
        return algorithm == Algorithm.ZLIB ? "MatroskaCompression[zlib]"
                : "MatroskaCompression[headerStripping=" + HexFormat.of().formatHex(strippedBytes) + "]";
    }
}
