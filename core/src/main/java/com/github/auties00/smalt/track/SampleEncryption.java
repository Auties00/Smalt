package com.github.auties00.smalt.track;

import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Objects;

/**
 * Describes how the data of one encrypted {@link Packet} is protected, as the ISO/IEC 23001-7 Common Encryption of
 * its container stores it: the scheme, the key identifier, the initialization vector and the subsample map that
 * separates the clear bytes from the protected ones. A demuxer that passes protected samples through without
 * decrypting them attaches it to each protected packet as {@link PacketSideData#encryption()}, and a muxer that
 * stores encrypted samples as they are writes it back, so an application can decrypt the packet itself or copy it to
 * another file without the key.
 *
 * <p>Instances are immutable and thread-safe; arrays are copied in and out.
 */
public final class SampleEncryption {
    private final String scheme;
    private final int cryptBlocks;
    private final int skipBlocks;
    private final byte[] keyId;
    private final byte[] iv;
    private final boolean constantIv;
    private final List<Subsample> subsamples;

    /**
     * Describes one subsample: a run of clear bytes followed by a run of protected bytes.
     *
     * @param clearBytes the number of clear bytes, from 0 to 65535
     * @param protectedBytes the number of protected bytes, from 0 to {@code 2^32 - 1}
     */
    public record Subsample(int clearBytes, long protectedBytes) {
        /**
         * Checks the byte counts.
         *
         * @throws IllegalArgumentException if a count is out of range
         */
        public Subsample {
            if (clearBytes < 0 || clearBytes > 0xFFFF || protectedBytes < 0 || protectedBytes > 0xFFFFFFFFL) {
                throw new IllegalArgumentException("subsample of " + clearBytes + " clear and " + protectedBytes
                        + " protected bytes");
            }
        }
    }

    private SampleEncryption(String scheme, int cryptBlocks, int skipBlocks, byte[] keyId, byte[] iv,
                             boolean constantIv, List<Subsample> subsamples) {
        this.scheme = scheme;
        this.cryptBlocks = cryptBlocks;
        this.skipBlocks = skipBlocks;
        this.keyId = keyId;
        this.iv = iv;
        this.constantIv = constantIv;
        this.subsamples = subsamples;
    }

    /**
     * Returns the description of a protected sample.
     *
     * @param scheme the four-character scheme type: {@code cenc}, {@code cbc1}, {@code cens} or {@code cbcs}
     * @param cryptBlocks the number of encrypted 16-byte blocks of the pattern, from 0 to 15; 0 with
     * {@code skipBlocks} 0 for no pattern
     * @param skipBlocks the number of clear 16-byte blocks of the pattern, from 0 to 15
     * @param keyId the 16-byte key identifier, copied
     * @param iv the 8- or 16-byte initialization vector, copied
     * @param constantIv whether {@code iv} is the constant vector every sample of the key shares rather than one
     * stored for this sample
     * @param subsamples the subsamples covering the data, or an empty list when the whole sample is protected
     * @return the description
     * @throws IllegalArgumentException if the scheme is not four characters, a pattern count is out of range, the key
     * identifier is not 16 bytes or the vector is not 8 or 16 bytes long
     */
    public static SampleEncryption of(String scheme, int cryptBlocks, int skipBlocks, byte[] keyId, byte[] iv,
                                      boolean constantIv, List<Subsample> subsamples) {
        Objects.requireNonNull(scheme, "scheme");
        if (scheme.length() != 4 || !scheme.chars().allMatch(c -> c >= 0x20 && c < 0x7F)) {
            throw new IllegalArgumentException("a scheme type has four printable characters, not '" + scheme + "'");
        }
        if (cryptBlocks < 0 || cryptBlocks > 15 || skipBlocks < 0 || skipBlocks > 15) {
            throw new IllegalArgumentException("pattern " + cryptBlocks + ":" + skipBlocks + " is outside 0..15");
        }
        if (keyId.length != 16) {
            throw new IllegalArgumentException("a key identifier must be 16 bytes, not " + keyId.length);
        }
        if (iv.length != 8 && iv.length != 16) {
            throw new IllegalArgumentException("an initialization vector must be 8 or 16 bytes, not " + iv.length);
        }
        return new SampleEncryption(scheme, cryptBlocks, skipBlocks, keyId.clone(), iv.clone(), constantIv,
                List.copyOf(subsamples));
    }

    /**
     * {@return the four-character scheme type: {@code cenc}, {@code cbc1}, {@code cens} or {@code cbcs}}
     */
    public String scheme() {
        return scheme;
    }

    /**
     * {@return the number of encrypted 16-byte blocks of the pattern, 0 when no pattern applies}
     */
    public int cryptBlocks() {
        return cryptBlocks;
    }

    /**
     * {@return the number of clear 16-byte blocks of the pattern}
     */
    public int skipBlocks() {
        return skipBlocks;
    }

    /**
     * {@return the 16-byte key identifier, a copy}
     */
    public byte[] keyId() {
        return keyId.clone();
    }

    /**
     * {@return the 8- or 16-byte initialization vector, a copy}
     */
    public byte[] iv() {
        return iv.clone();
    }

    /**
     * {@return whether {@link #iv()} is the constant vector every sample of the key shares, as {@code cbcs} uses,
     * rather than one stored for this sample}
     */
    public boolean constantIv() {
        return constantIv;
    }

    /**
     * {@return the subsamples covering the data, in order, or an empty list when the whole sample is protected}
     */
    public List<Subsample> subsamples() {
        return subsamples;
    }

    @Override
    public boolean equals(Object other) {
        return other instanceof SampleEncryption that && scheme.equals(that.scheme) && cryptBlocks == that.cryptBlocks
                && skipBlocks == that.skipBlocks && constantIv == that.constantIv && Arrays.equals(keyId, that.keyId)
                && Arrays.equals(iv, that.iv) && subsamples.equals(that.subsamples);
    }

    @Override
    public int hashCode() {
        return Objects.hash(scheme, Arrays.hashCode(keyId), Arrays.hashCode(iv), subsamples);
    }

    @Override
    public String toString() {
        return "SampleEncryption[scheme=" + scheme + ", pattern=" + cryptBlocks + ":" + skipBlocks + ", keyId="
                + HexFormat.of().formatHex(keyId) + ", iv=" + HexFormat.of().formatHex(iv)
                + (constantIv ? " (constant)" : "") + ", subsamples=" + subsamples.size() + "]";
    }
}
