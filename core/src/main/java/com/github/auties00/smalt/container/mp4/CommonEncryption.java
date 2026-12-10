package com.github.auties00.smalt.container.mp4;

import com.github.auties00.smalt.container.ProtectionSystem;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * Holds the settings of the ISO/IEC 23001-7 Common Encryption a {@link FragmentedMp4Muxer} or an {@link Mp4Muxer}
 * applies to the samples of its audio and video tracks. Instances are immutable and thread-safe; create them with
 * {@link #builder()} or a preset such as {@link #forCenc(byte[], byte[])}.
 *
 * <p>An encrypted track's sample entry becomes {@code encv} or {@code enca} with a {@code sinf} box naming the
 * scheme, the key identifier and, for {@link Scheme#CBCS}, the constant initialization vector; each fragment of a
 * fragmented file carries the initialization vectors and subsample maps of its samples in a {@code senc} box that
 * {@code saiz} and {@code saio} boxes locate, and the sample table of a progressive file holds those three boxes for
 * all its samples. Video samples are encrypted by subsample where the codec's ISOBMFF binding defines subsamples:
 * <ul>
 *   <li>H.264 and HEVC: NAL unit lengths, NAL unit headers, slice headers and every NAL unit other than a slice
 *       (H.264 slice data partitions included) stay clear;</li>
 *   <li>VP9: the uncompressed header of each frame and the superframe index stay clear, the compressed header and
 *       the tile data are protected;</li>
 *   <li>AV1: the tile data is protected, and every other byte (OBU headers, sequence, frame and tile group headers,
 *       tile sizes, OBUs without tiles) stays clear.</li>
 * </ul>
 * The protected part of each subsample is a whole number of 16-byte blocks, ending where the protected bytes end,
 * for the schemes other than {@link Scheme#CBCS} and for every VP9 track; under {@code CBCS} it starts right after
 * the clear bytes (the slice header, the uncompressed header, the start of a tile). A NAL unit, VP9 frame or AV1
 * sample whose headers cannot be read stays clear. The samples of the other video codecs are encrypted whole, with
 * one subsample covering the sample under {@link Scheme#CENS} and {@code CBCS} so that the pattern applies to it
 * whatever a reader assumes of a sample without a subsample map. Audio samples are encrypted whole. Text and data
 * tracks stay clear. The auxiliary information of one sample (its initialization vector and subsample map) is at
 * most 255 bytes, the size a {@code saiz} entry holds, so a video sample needing more subsamples (about 40 slices,
 * frames or tiles, a subsample having 6 bytes) is rejected with
 * {@link com.github.auties00.smalt.exception.MediaException.Unsupported} rather than left partly clear.
 *
 * <h2>Keys</h2>
 * Every track is encrypted with the {@linkplain #keyId() default key} unless a {@linkplain #trackKeys() track key}
 * names it, so that, for example, audio and video use different keys as the DASH-IF guidelines recommend. The track
 * encryption box of each track names its key, and the W3C Common PSSH box lists every key. With a
 * {@linkplain #keyRotation() key rotation} each track changes key every {@link #keyRotationMicros()}: the key of a
 * sample is the one the rotation gives for its track and its crypto period. The track encryption box then names no
 * key (its key identifier is all zeros, as Shaka Packager writes it), each fragment, or the sample table of a
 * progressive file, assigns its samples to sample encryption information groups ({@code sgpd} and {@code sbgp}
 * boxes of the {@code seig} grouping type) that name their keys, and the {@code pssh} boxes of the keys (the Common
 * PSSH box listing them and the {@linkplain Key#protectionSystems() boxes of each key}) are written into each
 * fragment whose samples use them, or into the movie box of a progressive file. The initialization vectors of a
 * track keep counting up across its keys.
 */
public final class CommonEncryption {
    /**
     * Enumerates the protection schemes of ISO/IEC 23001-7.
     */
    public enum Scheme {
        /**
         * AES-CTR over every protected byte ({@code cenc}), the scheme of DASH and of the Widevine and PlayReady
         * systems; HLS calls it {@code SAMPLE-AES-CTR}.
         */
        CENC,

        /**
         * AES-CBC over every whole protected block ({@code cbc1}).
         */
        CBC1,

        /**
         * AES-CTR over a pattern of the protected blocks of video ({@code cens}).
         */
        CENS,

        /**
         * AES-CBC over a pattern of the protected blocks of video with a constant initialization vector
         * ({@code cbcs}), the scheme of HLS {@code SAMPLE-AES} in fragmented MP4 and of FairPlay.
         */
        CBCS
    }

    /**
     * The system identifier of the W3C Common PSSH box ({@code 1077efec-c0b2-4d02-ace3-3c1e52e2fb4b}), which lists the
     * key identifiers of a file for the Clear Key system of Encrypted Media Extensions.
     */
    public static final String COMMON_SYSTEM_ID = "1077efecc0b24d02ace33c1e52e2fb4b";

    /**
     * Holds one content key: its 16-byte identifier, the 16-byte AES key and the protection system specific
     * headers a key rotation writes with it. Instances are immutable and thread-safe.
     */
    public static final class Key {
        private final byte[] keyId;
        private final byte[] key;
        private final List<ProtectionSystem> protectionSystems;

        private Key(byte[] keyId, byte[] key, List<ProtectionSystem> protectionSystems) {
            this.keyId = keyId;
            this.key = key;
            this.protectionSystems = protectionSystems;
        }

        /**
         * Returns a key without protection system specific headers.
         *
         * @param keyId the 16-byte key identifier, copied
         * @param key the 16-byte AES key, copied
         * @return the key
         * @throws IllegalArgumentException if the key identifier or the key is not 16 bytes long
         */
        public static Key of(byte[] keyId, byte[] key) {
            return of(keyId, key, List.of());
        }

        /**
         * Returns a key with the protection system specific headers of the digital rights management systems that
         * deliver it.
         *
         * @param keyId the 16-byte key identifier, copied
         * @param key the 16-byte AES key, copied
         * @param protectionSystems the headers; see {@link #protectionSystems()}
         * @return the key
         * @throws IllegalArgumentException if the key identifier or the key is not 16 bytes long
         */
        public static Key of(byte[] keyId, byte[] key, List<ProtectionSystem> protectionSystems) {
            if (keyId.length != 16) {
                throw new IllegalArgumentException("the key identifier must be 16 bytes, not " + keyId.length);
            }
            if (key.length != 16) {
                throw new IllegalArgumentException("the key must be 16 bytes, not " + key.length);
            }
            return new Key(keyId.clone(), key.clone(), List.copyOf(protectionSystems));
        }

        /**
         * {@return the 16-byte key identifier, a copy}
         */
        public byte[] keyId() {
            return keyId.clone();
        }

        /**
         * {@return the 16-byte AES key, a copy}
         */
        public byte[] key() {
            return key.clone();
        }

        /**
         * {@return the protection system specific headers of the key; empty for a key given without them}
         *
         * <p>The headers of a key a {@linkplain CommonEncryption#keyRotation() key rotation} gives are written into
         * each fragment whose samples use the key, or into the movie box of a progressive file. Those of the
         * default key and of the track keys are not written: the headers of a file whose keys do not rotate are
         * {@link CommonEncryption#protectionSystems()}.
         */
        public List<ProtectionSystem> protectionSystems() {
            return protectionSystems;
        }

        /**
         * {@return the key identifier, without a copy}
         */
        byte[] id() {
            return keyId;
        }

        /**
         * {@return the AES key, without a copy}
         */
        byte[] secret() {
            return key;
        }

        @Override
        public boolean equals(Object other) {
            return other instanceof Key that && Arrays.equals(keyId, that.keyId) && Arrays.equals(key, that.key)
                    && protectionSystems.equals(that.protectionSystems);
        }

        @Override
        public int hashCode() {
            return Arrays.hashCode(keyId);
        }

        /**
         * {@inheritDoc}
         *
         * <p>The key is not shown.
         */
        @Override
        public String toString() {
            return "Key[keyId=" + HexFormat.of().formatHex(keyId) + ", protectionSystems=" + protectionSystems.size()
                    + "]";
        }
    }

    /**
     * Gives the key of each crypto period of a track whose keys rotate.
     *
     * <p>A muxer asks for the key of a track and period the first time a sample of that period needs it, from the
     * thread that writes the packets; a rotation shared by several muxers may be called from several threads at
     * once. Each period should have its own key: the key identifier, which each fragment names, tells a player which
     * key to request.
     */
    @FunctionalInterface
    public interface KeyRotation {
        /**
         * Returns the key of a crypto period.
         *
         * @param trackId the identifier of the track, as {@link com.github.auties00.smalt.track.Track#id()} gives it
         * @param period the crypto period: the decoding timestamp of the sample's packet in microseconds (its
         * presentation timestamp when it has none), divided by {@link CommonEncryption#keyRotationMicros()} and
         * rounded down, negative for a packet before zero
         * @return the key
         */
        Key key(int trackId, long period);
    }

    private final Scheme scheme;
    private final byte[] keyId;
    private final byte[] key;

    /**
     * The initialization vector, or {@code null} for a random one.
     */
    private final byte[] initializationVector;
    private final int cryptBlocks;
    private final int skipBlocks;
    private final List<byte[]> protectionSystems;
    private final boolean commonProtectionSystem;
    private final Map<Integer, Key> trackKeys;

    /**
     * The key rotation, or {@code null} for fixed keys.
     */
    private final KeyRotation keyRotation;
    private final long keyRotationMicros;

    private CommonEncryption(Builder builder) {
        this.scheme = builder.scheme;
        this.keyId = builder.keyId;
        this.key = builder.key;
        this.initializationVector = builder.initializationVector;
        this.cryptBlocks = builder.cryptBlocks;
        this.skipBlocks = builder.skipBlocks;
        this.protectionSystems = builder.protectionSystems;
        this.commonProtectionSystem = builder.commonProtectionSystem;
        this.trackKeys = Collections.unmodifiableMap(new LinkedHashMap<>(builder.trackKeys));
        this.keyRotation = builder.keyRotation;
        this.keyRotationMicros = builder.keyRotationMicros;
    }

    /**
     * Returns the {@link Scheme#CENC} encryption of one key, with random initialization vectors.
     *
     * @param keyId the 16-byte key identifier, copied
     * @param key the 16-byte AES key, copied
     * @return the settings
     * @throws IllegalArgumentException if the key identifier or the key is not 16 bytes long
     */
    public static CommonEncryption forCenc(byte[] keyId, byte[] key) {
        return builder().scheme(Scheme.CENC).keyId(keyId).key(key).build();
    }

    /**
     * Returns the {@link Scheme#CBCS} encryption of one key, with the 1:9 pattern and a random constant
     * initialization vector.
     *
     * @param keyId the 16-byte key identifier, copied
     * @param key the 16-byte AES key, copied
     * @return the settings
     * @throws IllegalArgumentException if the key identifier or the key is not 16 bytes long
     */
    public static CommonEncryption forCbcs(byte[] keyId, byte[] key) {
        return builder().scheme(Scheme.CBCS).keyId(keyId).key(key).build();
    }

    /**
     * Returns a builder of the {@link Scheme#CENC} scheme, whose key identifier and key must be set unless the keys
     * rotate.
     *
     * @return the builder
     */
    public static Builder builder() {
        return new Builder();
    }

    /**
     * Returns a builder initialized with these settings.
     *
     * @return the builder
     */
    public Builder toBuilder() {
        var builder = new Builder();
        builder.scheme = scheme;
        builder.keyId = keyId;
        builder.key = key;
        builder.initializationVector = initializationVector;
        builder.cryptBlocks = cryptBlocks;
        builder.skipBlocks = skipBlocks;
        builder.protectionSystems = protectionSystems;
        builder.commonProtectionSystem = commonProtectionSystem;
        builder.trackKeys.putAll(trackKeys);
        builder.keyRotation = keyRotation;
        builder.keyRotationMicros = keyRotationMicros;
        return builder;
    }

    /**
     * {@return the protection scheme; {@link Scheme#CENC} by default}
     */
    public Scheme scheme() {
        return scheme;
    }

    /**
     * {@return the 16-byte identifier of the default key, a copy; all zeros under a key rotation built without a
     * default key}
     */
    public byte[] keyId() {
        return keyId.clone();
    }

    /**
     * {@return the 16-byte default AES key, a copy, which encrypts every track without a {@linkplain #trackKeys()
     * track key}; all zeros under a key rotation built without a default key}
     */
    public byte[] key() {
        return key.clone();
    }

    /**
     * {@return the keys of the tracks that do not use the default key, by track identifier, unmodifiable; empty by
     * default}
     */
    public Map<Integer, Key> trackKeys() {
        return trackKeys;
    }

    /**
     * {@return the key rotation, or empty for fixed keys; empty by default}
     *
     * <p>Under a rotation the default key and the track keys are not used: every sample takes the key the rotation
     * gives for its track and crypto period.
     */
    public Optional<KeyRotation> keyRotation() {
        return Optional.ofNullable(keyRotation);
    }

    /**
     * {@return the length of a crypto period of the {@link #keyRotation()} in microseconds, or 0 without a rotation}
     */
    public long keyRotationMicros() {
        return keyRotationMicros;
    }

    /**
     * Returns the key of the samples of a track encrypted with fixed keys.
     *
     * @param trackId the track identifier
     * @return the track key, or the default key
     */
    Key fixedKey(int trackId) {
        var own = trackKeys.get(trackId);
        return own != null ? own : new Key(keyId, key, List.of());
    }

    /**
     * {@return the initialization vector, a copy, or empty for a random one; empty by default}
     *
     * <p>With {@link Scheme#CBCS} it is the constant initialization vector of every sample, 16 bytes. With the other
     * schemes it is the initialization vector of each track's first sample, which the next samples count up from:
     * 8 or 16 bytes for {@link Scheme#CENC} and {@link Scheme#CENS}, whose 8-byte vectors grow by one per sample and
     * 16-byte vectors by the number of 16-byte blocks the previous sample spans, and 16 bytes for
     * {@link Scheme#CBC1}, which grows by one per sample. A random vector is 8 bytes for the counter schemes and 16
     * for the others, drawn from a strong random source for each track.
     */
    public Optional<byte[]> initializationVector() {
        return Optional.ofNullable(initializationVector).map(byte[]::clone);
    }

    /**
     * {@return the number of encrypted 16-byte blocks of the video pattern of {@link Scheme#CENS} and
     * {@link Scheme#CBCS}, from 1 to 15; 1 by default}
     *
     * <p>Within each protected range of a video sample, {@code cryptBlocks} encrypted blocks alternate with
     * {@link #skipBlocks()} clear ones. Audio is encrypted in whole blocks, without a pattern, as are the other
     * schemes.
     */
    public int cryptBlocks() {
        return cryptBlocks;
    }

    /**
     * {@return the number of clear 16-byte blocks of the video pattern, from 0 to 15; 9 by default}
     */
    public int skipBlocks() {
        return skipBlocks;
    }

    /**
     * {@return the protection system specific header boxes ({@code pssh}) written into the movie box, each a whole
     * box, copies; empty by default}
     */
    public List<byte[]> protectionSystems() {
        var copies = new ArrayList<byte[]>(protectionSystems.size());
        for (var box : protectionSystems) {
            copies.add(box.clone());
        }
        return List.copyOf(copies);
    }

    /**
     * {@return whether the file carries the W3C Common PSSH box of {@link #COMMON_SYSTEM_ID}, which lists the key
     * identifiers: those of the default key and of the track keys in the movie box, or, under a key rotation, those
     * of the keys of each fragment in the fragment; {@code true} by default}
     */
    public boolean commonProtectionSystem() {
        return commonProtectionSystem;
    }

    @Override
    public boolean equals(Object other) {
        if (!(other instanceof CommonEncryption that) || scheme != that.scheme || cryptBlocks != that.cryptBlocks
                || skipBlocks != that.skipBlocks || commonProtectionSystem != that.commonProtectionSystem
                || !Arrays.equals(keyId, that.keyId) || !Arrays.equals(key, that.key)
                || !Arrays.equals(initializationVector, that.initializationVector)
                || protectionSystems.size() != that.protectionSystems.size() || !trackKeys.equals(that.trackKeys)
                || !Objects.equals(keyRotation, that.keyRotation) || keyRotationMicros != that.keyRotationMicros) {
            return false;
        }
        for (var index = 0; index < protectionSystems.size(); index++) {
            if (!Arrays.equals(protectionSystems.get(index), that.protectionSystems.get(index))) {
                return false;
            }
        }
        return true;
    }

    @Override
    public int hashCode() {
        return Objects.hash(scheme, Arrays.hashCode(keyId), cryptBlocks, skipBlocks, commonProtectionSystem, trackKeys,
                keyRotationMicros);
    }

    /**
     * {@inheritDoc}
     *
     * <p>The keys are not shown.
     */
    @Override
    public String toString() {
        return "CommonEncryption[scheme=" + scheme + ", keyId=" + HexFormat.of().formatHex(keyId) + ", pattern="
                + cryptBlocks + ":" + skipBlocks + ", protectionSystems=" + protectionSystems.size()
                + ", commonProtectionSystem=" + commonProtectionSystem + ", trackKeys=" + trackKeys.values()
                + ", keyRotationMicros=" + keyRotationMicros + "]";
    }

    /**
     * Assembles {@link CommonEncryption} setting by setting.
     *
     * <p>Setters reject {@code null} and store their values unchecked; {@link #build()} checks them. Instances are not
     * thread-safe.
     */
    public static final class Builder {
        private Scheme scheme = Scheme.CENC;
        private byte[] keyId;
        private byte[] key;
        private byte[] initializationVector;
        private int cryptBlocks = 1;
        private int skipBlocks = 9;
        private List<byte[]> protectionSystems = List.of();
        private boolean commonProtectionSystem = true;
        private final Map<Integer, Key> trackKeys = new LinkedHashMap<>();
        private KeyRotation keyRotation;
        private long keyRotationMicros;

        private Builder() {
        }

        /**
         * Sets the protection scheme; see {@link CommonEncryption#scheme()}.
         *
         * @param scheme the value
         * @return this builder
         */
        public Builder scheme(Scheme scheme) {
            this.scheme = Objects.requireNonNull(scheme, "scheme");
            return this;
        }

        /**
         * Sets the identifier of the default key; see {@link CommonEncryption#keyId()}.
         *
         * @param keyId the value, copied
         * @return this builder
         */
        public Builder keyId(byte[] keyId) {
            this.keyId = keyId.clone();
            return this;
        }

        /**
         * Sets the default key; see {@link CommonEncryption#key()}.
         *
         * @param key the value, copied
         * @return this builder
         */
        public Builder key(byte[] key) {
            this.key = key.clone();
            return this;
        }

        /**
         * Sets the key of one track; see {@link CommonEncryption#trackKeys()}.
         *
         * @param trackId the identifier of the track
         * @param key the key of the track
         * @return this builder
         */
        public Builder trackKey(int trackId, Key key) {
            trackKeys.put(trackId, Objects.requireNonNull(key, "key"));
            return this;
        }

        /**
         * Encrypts every track with the default key, the default; see {@link CommonEncryption#trackKeys()}.
         *
         * @return this builder
         */
        public Builder noTrackKeys() {
            trackKeys.clear();
            return this;
        }

        /**
         * Rotates the keys; see {@link CommonEncryption#keyRotation()}.
         *
         * @param periodMicros the length of a crypto period in microseconds
         * @param rotation the keys of the periods
         * @return this builder
         */
        public Builder keyRotation(long periodMicros, KeyRotation rotation) {
            this.keyRotation = Objects.requireNonNull(rotation, "rotation");
            this.keyRotationMicros = periodMicros;
            return this;
        }

        /**
         * Encrypts with fixed keys, the default; see {@link CommonEncryption#keyRotation()}.
         *
         * @return this builder
         */
        public Builder noKeyRotation() {
            this.keyRotation = null;
            this.keyRotationMicros = 0;
            return this;
        }

        /**
         * Sets the initialization vector; see {@link CommonEncryption#initializationVector()}.
         *
         * @param vector the value, copied
         * @return this builder
         */
        public Builder initializationVector(byte[] vector) {
            this.initializationVector = vector.clone();
            return this;
        }

        /**
         * Draws a random initialization vector for each track, the default; see
         * {@link CommonEncryption#initializationVector()}.
         *
         * @return this builder
         */
        public Builder randomInitializationVector() {
            this.initializationVector = null;
            return this;
        }

        /**
         * Sets the video pattern; see {@link CommonEncryption#cryptBlocks()} and {@link CommonEncryption#skipBlocks()}.
         *
         * @param cryptBlocks the number of encrypted blocks
         * @param skipBlocks the number of clear blocks
         * @return this builder
         */
        public Builder pattern(int cryptBlocks, int skipBlocks) {
            this.cryptBlocks = cryptBlocks;
            this.skipBlocks = skipBlocks;
            return this;
        }

        /**
         * Sets the protection system specific header boxes; see {@link CommonEncryption#protectionSystems()}.
         *
         * @param boxes the {@code pssh} boxes, each copied
         * @return this builder
         */
        public Builder protectionSystems(List<byte[]> boxes) {
            var copies = new ArrayList<byte[]>(boxes.size());
            for (var box : boxes) {
                copies.add(Objects.requireNonNull(box, "box").clone());
            }
            this.protectionSystems = List.copyOf(copies);
            return this;
        }

        /**
         * Writes no protection system specific header box of the application, the default; see
         * {@link CommonEncryption#protectionSystems()}.
         *
         * @return this builder
         */
        public Builder noProtectionSystems() {
            this.protectionSystems = List.of();
            return this;
        }

        /**
         * Sets whether the W3C Common PSSH box is written; see {@link CommonEncryption#commonProtectionSystem()}.
         *
         * @param enabled the value
         * @return this builder
         */
        public Builder commonProtectionSystem(boolean enabled) {
            this.commonProtectionSystem = enabled;
            return this;
        }

        /**
         * Builds the settings.
         *
         * @return the settings
         * @throws IllegalArgumentException if the default key identifier or key is missing without a key rotation or
         * is not 16 bytes long, the initialization vector has a size the scheme does not take, the pattern is out of
         * range, a protection system box is not a whole {@code pssh} box, or the crypto period is not positive
         */
        public CommonEncryption build() {
            if (keyRotation != null && keyRotationMicros <= 0) {
                throw new IllegalArgumentException("the crypto period must be positive, not " + keyRotationMicros);
            }
            var rotating = keyRotation != null && keyId == null && key == null;
            if (!rotating && (keyId == null || keyId.length != 16)) {
                throw new IllegalArgumentException("the key identifier must be 16 bytes"
                        + (keyId == null ? "" : ", not " + keyId.length));
            }
            if (!rotating && (key == null || key.length != 16)) {
                throw new IllegalArgumentException("the key must be 16 bytes" + (key == null ? "" : ", not " + key.length));
            }
            if (initializationVector != null) {
                var size = initializationVector.length;
                var valid = switch (scheme) {
                    case CENC, CENS -> size == 8 || size == 16;
                    case CBC1, CBCS -> size == 16;
                };
                if (!valid) {
                    throw new IllegalArgumentException("a " + scheme + " initialization vector cannot be " + size
                            + " bytes");
                }
            }
            if (cryptBlocks < 1 || cryptBlocks > 15 || skipBlocks < 0 || skipBlocks > 15) {
                throw new IllegalArgumentException("pattern " + cryptBlocks + ":" + skipBlocks
                        + " is outside 1..15 encrypted and 0..15 clear blocks");
            }
            for (var box : protectionSystems) {
                if (box.length < 32 || ((box[0] & 0xFFL) << 24 | (box[1] & 0xFF) << 16 | (box[2] & 0xFF) << 8
                        | (box[3] & 0xFF)) != box.length || box[4] != 'p' || box[5] != 's' || box[6] != 's'
                        || box[7] != 'h') {
                    throw new IllegalArgumentException("a protection system box must be a whole pssh box");
                }
            }
            if (rotating) {
                keyId = new byte[16];
                key = new byte[16];
            }
            return new CommonEncryption(this);
        }
    }
}
