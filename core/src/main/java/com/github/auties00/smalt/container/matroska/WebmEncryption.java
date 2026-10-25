package com.github.auties00.smalt.container.matroska;

import java.util.Arrays;
import java.util.Collections;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/**
 * Holds the settings of the WebM encryption (the WebM Project's "WebM Encryption" 1.1, RFC 9559 section 14) a
 * {@link MatroskaMuxer} applies to the frames of its audio and video tracks. Instances are immutable and
 * thread-safe; create them with {@link #of(byte[], byte[])} or {@link #builder()}.
 *
 * <p>Each encrypted track gets a {@code ContentEncoding} of {@code ContentEncodingType} 1 holding a
 * {@code ContentEncryption} with {@code ContentEncAlgo} 5 (AES), the {@code ContentEncKeyID} of its key and
 * {@code AESSettingsCipherMode} 1 (CTR). Every block of the track starts with the signal byte of the format. A frame
 * of the {@linkplain #clearLeadMicros() clear lead} follows it unencrypted; every other frame is encrypted whole
 * (the full-sample format): the signal byte, the 8-byte initialization vector, then the frame encrypted with AES-128
 * in counter mode from the counter block made of the initialization vector and a 64-bit block counter starting at
 * zero. The initialization vectors of a track count up by one from frame to frame, as unsigned 64-bit numbers.
 * Text and data tracks stay clear, and so do the {@code BlockAdditions} of a block (an alpha frame, an HDR10+
 * message). {@link com.github.auties00.smalt.container.DemuxerOptions#decryptionKeys()} decrypts the frames with the
 * same keys.
 */
public final class WebmEncryption {
    /**
     * The size of an AES-128 key.
     */
    private static final int KEY_SIZE = 16;

    /**
     * The size of a WebM initialization vector.
     */
    static final int IV_SIZE = 8;

    private final byte[] keyId;
    private final byte[] key;
    private final Map<Integer, byte[][]> trackKeys;
    private final byte[] initializationVector;
    private final long clearLeadMicros;

    private WebmEncryption(byte[] keyId, byte[] key, Map<Integer, byte[][]> trackKeys, byte[] initializationVector,
                           long clearLeadMicros) {
        this.keyId = keyId;
        this.key = key;
        this.trackKeys = trackKeys;
        this.initializationVector = initializationVector;
        this.clearLeadMicros = clearLeadMicros;
    }

    /**
     * Returns the encryption of every audio and video track with one key, random initialization vectors and no
     * clear lead.
     *
     * @param keyId the key identifier, copied; at least one byte, usually 16
     * @param key the AES-128 key, copied; 16 bytes
     * @return the settings
     * @throws IllegalArgumentException if the key identifier is empty or the key is not 16 bytes
     */
    public static WebmEncryption of(byte[] keyId, byte[] key) {
        return builder().keyId(keyId).key(key).build();
    }

    /**
     * Returns a builder with no key, random initialization vectors and no clear lead.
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
        builder.keyId = keyId;
        builder.key = key;
        builder.trackKeys.putAll(trackKeys);
        builder.initializationVector = initializationVector;
        builder.clearLeadMicros = clearLeadMicros;
        return builder;
    }

    /**
     * {@return the identifier of the key of the tracks without a {@linkplain #trackKeyId(int) key of their own}, a
     * copy}
     */
    public byte[] keyId() {
        return keyId.clone();
    }

    /**
     * {@return the key of the tracks without a key of their own, a copy}
     */
    public byte[] key() {
        return key.clone();
    }

    /**
     * Returns the identifier of the key that encrypts a track.
     *
     * @param trackId the track identifier
     * @return the identifier of the track's own key, or of the default key, a copy
     */
    public byte[] trackKeyId(int trackId) {
        var own = trackKeys.get(trackId);
        return (own != null ? own[0] : keyId).clone();
    }

    /**
     * Returns the key that encrypts a track.
     *
     * @param trackId the track identifier
     * @return the track's own key, or the default key, a copy
     */
    public byte[] trackKey(int trackId) {
        var own = trackKeys.get(trackId);
        return (own != null ? own[1] : key).clone();
    }

    /**
     * {@return the identifiers of the tracks with a key of their own}
     */
    public Set<Integer> keyedTracks() {
        return Collections.unmodifiableSet(trackKeys.keySet());
    }

    /**
     * {@return the initialization vector of each track's first encrypted frame, 8 bytes, a copy, or empty for a
     * random one drawn for each track from a strong random source; empty by default}
     *
     * <p>The WebM encryption format asks for a random first vector; a fixed one serves reproducible output.
     */
    public Optional<byte[]> initializationVector() {
        return Optional.ofNullable(initializationVector).map(byte[]::clone);
    }

    /**
     * {@return the length of the clear lead in microseconds: the frames whose presentation time is below it are left
     * unencrypted, behind a signal byte, so that a player starts before it has the key (the format's "fast startup"
     * recommendation); 0 by default}
     */
    public long clearLeadMicros() {
        return clearLeadMicros;
    }

    @Override
    public boolean equals(Object other) {
        if (!(other instanceof WebmEncryption that) || clearLeadMicros != that.clearLeadMicros
                || !Arrays.equals(keyId, that.keyId) || !Arrays.equals(key, that.key)
                || !Arrays.equals(initializationVector, that.initializationVector)
                || !trackKeys.keySet().equals(that.trackKeys.keySet())) {
            return false;
        }
        for (var entry : trackKeys.entrySet()) {
            if (!Arrays.deepEquals(entry.getValue(), that.trackKeys.get(entry.getKey()))) {
                return false;
            }
        }
        return true;
    }

    @Override
    public int hashCode() {
        return Objects.hash(Arrays.hashCode(keyId), trackKeys.keySet(), clearLeadMicros);
    }

    @Override
    public String toString() {
        return "WebmEncryption[keyId=" + HexFormat.of().formatHex(keyId) + ", keyedTracks=" + trackKeys.keySet()
                + ", initializationVector=" + (initializationVector == null ? "random"
                : HexFormat.of().formatHex(initializationVector)) + ", clearLeadMicros=" + clearLeadMicros + "]";
    }

    /**
     * Assembles {@link WebmEncryption} settings. Setters copy the arrays they take; {@link #build()} checks the
     * sizes. Instances are not thread-safe.
     */
    public static final class Builder {
        private byte[] keyId;
        private byte[] key;
        private final Map<Integer, byte[][]> trackKeys = new LinkedHashMap<>();
        private byte[] initializationVector;
        private long clearLeadMicros;

        private Builder() {
        }

        /**
         * Sets the identifier of the default key; see {@link WebmEncryption#keyId()}.
         *
         * @param keyId the value, copied
         * @return this builder
         */
        public Builder keyId(byte[] keyId) {
            this.keyId = Objects.requireNonNull(keyId, "keyId").clone();
            return this;
        }

        /**
         * Sets the default key; see {@link WebmEncryption#key()}.
         *
         * @param key the value, copied
         * @return this builder
         */
        public Builder key(byte[] key) {
            this.key = Objects.requireNonNull(key, "key").clone();
            return this;
        }

        /**
         * Gives a track a key of its own; see {@link WebmEncryption#trackKey(int)}.
         *
         * @param trackId the track identifier
         * @param keyId the key identifier, copied
         * @param key the key, copied
         * @return this builder
         */
        public Builder trackKey(int trackId, byte[] keyId, byte[] key) {
            trackKeys.put(trackId, new byte[][]{Objects.requireNonNull(keyId, "keyId").clone(),
                    Objects.requireNonNull(key, "key").clone()});
            return this;
        }

        /**
         * Sets the first initialization vector; see {@link WebmEncryption#initializationVector()}.
         *
         * @param vector the value, copied
         * @return this builder
         */
        public Builder initializationVector(byte[] vector) {
            this.initializationVector = Objects.requireNonNull(vector, "vector").clone();
            return this;
        }

        /**
         * Draws a random first initialization vector for each track, the default; see
         * {@link WebmEncryption#initializationVector()}.
         *
         * @return this builder
         */
        public Builder randomInitializationVector() {
            this.initializationVector = null;
            return this;
        }

        /**
         * Sets the clear lead; see {@link WebmEncryption#clearLeadMicros()}.
         *
         * @param micros the value
         * @return this builder
         */
        public Builder clearLeadMicros(long micros) {
            this.clearLeadMicros = micros;
            return this;
        }

        /**
         * Builds the settings.
         *
         * @return the settings
         * @throws IllegalArgumentException if a key identifier is missing or empty, a key is missing or not 16 bytes,
         * the initialization vector is not 8 bytes, or the clear lead is negative
         */
        public WebmEncryption build() {
            checkKey(keyId, key);
            for (var entry : trackKeys.values()) {
                checkKey(entry[0], entry[1]);
            }
            if (initializationVector != null && initializationVector.length != IV_SIZE) {
                throw new IllegalArgumentException("a WebM initialization vector is " + IV_SIZE + " bytes, not "
                        + initializationVector.length);
            }
            if (clearLeadMicros < 0) {
                throw new IllegalArgumentException("the clear lead must not be negative, not " + clearLeadMicros);
            }
            var keys = new LinkedHashMap<Integer, byte[][]>();
            for (var entry : trackKeys.entrySet()) {
                keys.put(entry.getKey(), new byte[][]{entry.getValue()[0].clone(), entry.getValue()[1].clone()});
            }
            return new WebmEncryption(keyId.clone(), key.clone(), Collections.unmodifiableMap(keys),
                    initializationVector == null ? null : initializationVector.clone(), clearLeadMicros);
        }

        /**
         * Checks a key and its identifier.
         *
         * @param keyId the identifier, or {@code null}
         * @param key the key, or {@code null}
         * @throws IllegalArgumentException if either is missing, the identifier is empty or the key is not 16 bytes
         */
        private static void checkKey(byte[] keyId, byte[] key) {
            if (keyId == null || keyId.length == 0) {
                throw new IllegalArgumentException("the key identifier must not be empty");
            }
            if (key == null || key.length != KEY_SIZE) {
                throw new IllegalArgumentException("the key must be " + KEY_SIZE + " bytes"
                        + (key == null ? "" : ", not " + key.length));
            }
        }
    }
}
