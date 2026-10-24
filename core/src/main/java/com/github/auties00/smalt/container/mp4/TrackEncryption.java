package com.github.auties00.smalt.container.mp4;

import com.github.auties00.smalt.internal.cenc.CencScheme;
import com.github.auties00.smalt.internal.io.FourCc;

import java.util.Arrays;
import java.util.HexFormat;
import java.util.Objects;
import java.util.Optional;

/**
 * Describes how the samples of a protected MP4 track are encrypted: the protection scheme information box
 * ({@code sinf}) of its sample entry, with the scheme ({@code schm}) and the defaults of its track encryption box
 * ({@code tenc}, ISO/IEC 23001-7 clause 8.2). {@link Mp4Demuxer#trackEncryption}
 * reads it from a file, and {@link FragmentedMp4Muxer#setEncryption} and {@link Mp4Muxer#setEncryption} write it
 * for a track whose packets keep their encryption.
 *
 * <p>The defaults apply to every sample no sample encryption information group ({@code seig}) overrides: a file
 * whose keys rotate, or whose first samples are clear, assigns other keys or no protection to groups of samples, and
 * each packet a demuxer passes through encrypted names its own key identifier in its
 * {@link com.github.auties00.smalt.track.SampleEncryption}.
 *
 * <p>Instances are immutable and thread-safe.
 */
public final class TrackEncryption {
    private final CommonEncryption.Scheme scheme;
    private final String originalFormat;
    private final boolean defaultProtected;
    private final byte[] defaultKeyId;
    private final int perSampleIvSize;
    private final byte[] constantIv;
    private final int cryptBlocks;
    private final int skipBlocks;

    private TrackEncryption(CommonEncryption.Scheme scheme, String originalFormat,
                            boolean defaultProtected, byte[] defaultKeyId, int perSampleIvSize, byte[] constantIv,
                            int cryptBlocks, int skipBlocks) {
        this.scheme = scheme;
        this.originalFormat = originalFormat;
        this.defaultProtected = defaultProtected;
        this.defaultKeyId = defaultKeyId;
        this.perSampleIvSize = perSampleIvSize;
        this.constantIv = constantIv;
        this.cryptBlocks = cryptBlocks;
        this.skipBlocks = skipBlocks;
    }

    /**
     * Describes the protection a sample entry declares.
     *
     * @param protection the protection of the entry
     * @return the description
     */
    static TrackEncryption of(TrackProtection protection) {
        var defaults = protection.defaults();
        return new TrackEncryption(scheme(protection.scheme()),
                FourCc.printable(protection.originalFormat()), defaults != null && defaults.isProtected(),
                defaults == null ? new byte[16] : defaults.keyId().clone(), defaults == null ? 0 : defaults.ivSize(),
                defaults == null || defaults.constantIv() == null ? null : defaults.constantIv().clone(),
                defaults == null ? 0 : defaults.crypt(), defaults == null ? 0 : defaults.skip());
    }

    /**
     * Returns the public scheme of an internal one.
     *
     * @param scheme the internal scheme
     * @return the same scheme
     */
    static CommonEncryption.Scheme scheme(CencScheme scheme) {
        return switch (scheme) {
            case CENC -> CommonEncryption.Scheme.CENC;
            case CBC1 -> CommonEncryption.Scheme.CBC1;
            case CENS -> CommonEncryption.Scheme.CENS;
            case CBCS -> CommonEncryption.Scheme.CBCS;
        };
    }

    /**
     * Returns the internal scheme of a public one.
     *
     * @param scheme the public scheme
     * @return the same scheme
     */
    static CencScheme scheme(CommonEncryption.Scheme scheme) {
        return switch (scheme) {
            case CENC -> CencScheme.CENC;
            case CBC1 -> CencScheme.CBC1;
            case CENS -> CencScheme.CENS;
            case CBCS -> CencScheme.CBCS;
        };
    }

    /**
     * {@return the protection scheme}
     */
    public CommonEncryption.Scheme scheme() {
        return scheme;
    }

    /**
     * {@return the four-character sample entry type of the clear samples, from the {@code frma} box, such as
     * {@code avc1} or {@code mp4a}}
     */
    public String originalFormat() {
        return originalFormat;
    }

    /**
     * {@return whether the samples no sample group overrides are encrypted; {@code false} for a track whose scheme
     * information has no track encryption box, as multi-key files have, whose protected samples all belong to
     * sample groups}
     */
    public boolean defaultProtected() {
        return defaultProtected;
    }

    /**
     * {@return the default 16-byte key identifier, a copy; all zeros when the track has no default key, as a track
     * whose keys rotate declares}
     */
    public byte[] defaultKeyId() {
        return defaultKeyId.clone();
    }

    /**
     * {@return the size of the initialization vector each sample stores: 8 or 16 bytes, or 0 when the samples share
     * the {@link #constantIv()}}
     */
    public int perSampleIvSize() {
        return perSampleIvSize;
    }

    /**
     * {@return the constant initialization vector every sample shares, a copy, or empty when each sample stores its
     * own}
     */
    public Optional<byte[]> constantIv() {
        return Optional.ofNullable(constantIv).map(byte[]::clone);
    }

    /**
     * {@return the number of encrypted 16-byte blocks of the pattern of {@code cens} and {@code cbcs}, 0 for the
     * schemes without a pattern}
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

    @Override
    public boolean equals(Object other) {
        return other instanceof TrackEncryption that && scheme == that.scheme
                && originalFormat.equals(that.originalFormat) && defaultProtected == that.defaultProtected
                && Arrays.equals(defaultKeyId, that.defaultKeyId) && perSampleIvSize == that.perSampleIvSize
                && Arrays.equals(constantIv, that.constantIv) && cryptBlocks == that.cryptBlocks
                && skipBlocks == that.skipBlocks;
    }

    @Override
    public int hashCode() {
        return Objects.hash(scheme, originalFormat, Arrays.hashCode(defaultKeyId), perSampleIvSize);
    }

    @Override
    public String toString() {
        return "TrackEncryption[scheme=" + scheme + ", originalFormat=" + originalFormat
                + ", defaultProtected=" + defaultProtected + ", defaultKeyId=" + HexFormat.of().formatHex(defaultKeyId)
                + ", perSampleIvSize=" + perSampleIvSize + ", constantIv="
                + (constantIv == null ? "none" : HexFormat.of().formatHex(constantIv)) + ", pattern=" + cryptBlocks
                + ":" + skipBlocks + "]";
    }
}
