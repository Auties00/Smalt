package com.github.auties00.smalt.container.dash;

import com.github.auties00.smalt.container.ProtectionSystem;

import java.util.Arrays;
import java.util.HexFormat;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/**
 * Describes one {@code ContentProtection} descriptor of a DASH manifest (ISO/IEC 23009-1 clause 5.8.4.1), which an
 * adaptation set or a representation carries to say how its segments are protected: the
 * {@code urn:mpeg:dash:mp4protection:2011} descriptor naming the Common Encryption scheme in its {@code value} and
 * the default key identifier in its {@code cenc:default_KID} attribute (ISO/IEC 23001-7 clause 11.2), and one
 * descriptor per digital rights management system, whose scheme is {@code urn:uuid:} followed by the system
 * identifier and which may hold the system's {@code pssh} box in a {@code cenc:pssh} element.
 *
 * <p>Instances are immutable and thread-safe.
 */
public final class ContentProtection {
    /**
     * The scheme of the descriptor that signals Common Encryption, {@code urn:mpeg:dash:mp4protection:2011}.
     */
    public static final String MP4_PROTECTION = "urn:mpeg:dash:mp4protection:2011";

    private final String schemeIdUri;
    private final String value;
    private final byte[] defaultKeyId;
    private final ProtectionSystem protectionSystem;

    private ContentProtection(String schemeIdUri, String value, byte[] defaultKeyId,
                              ProtectionSystem protectionSystem) {
        this.schemeIdUri = schemeIdUri;
        this.value = value;
        this.defaultKeyId = defaultKeyId;
        this.protectionSystem = protectionSystem;
    }

    /**
     * Returns a descriptor.
     *
     * @param schemeIdUri the scheme of the descriptor
     * @param value the value, or {@code null} when it has none
     * @param defaultKeyId the 16-byte default key identifier, copied, or {@code null} when it declares none
     * @param protectionSystem the {@code pssh} box it holds, or {@code null} when it holds none
     * @return the descriptor
     * @throws IllegalArgumentException if the default key identifier is not 16 bytes long
     */
    public static ContentProtection of(String schemeIdUri, String value, byte[] defaultKeyId,
                                       ProtectionSystem protectionSystem) {
        Objects.requireNonNull(schemeIdUri, "schemeIdUri");
        if (defaultKeyId != null && defaultKeyId.length != 16) {
            throw new IllegalArgumentException("a key identifier must be 16 bytes, not " + defaultKeyId.length);
        }
        return new ContentProtection(schemeIdUri, value, defaultKeyId == null ? null : defaultKeyId.clone(),
                protectionSystem);
    }

    /**
     * {@return the scheme of the descriptor, such as {@link #MP4_PROTECTION} or {@code urn:uuid:} and a system
     * identifier}
     */
    public String schemeIdUri() {
        return schemeIdUri;
    }

    /**
     * {@return the value of the descriptor, such as the scheme type {@code cenc} or {@code cbcs} of the
     * {@link #MP4_PROTECTION} descriptor, or empty when it has none}
     */
    public Optional<String> value() {
        return Optional.ofNullable(value);
    }

    /**
     * {@return the default key identifier of the {@code cenc:default_KID} attribute, a copy, or empty when the
     * descriptor declares none}
     */
    public Optional<byte[]> defaultKeyId() {
        return Optional.ofNullable(defaultKeyId).map(byte[]::clone);
    }

    /**
     * {@return the identifier of the digital rights management system a {@code urn:uuid:} scheme names, or empty
     * for another scheme}
     */
    public Optional<UUID> systemId() {
        var prefix = "urn:uuid:";
        if (!schemeIdUri.regionMatches(true, 0, prefix, 0, prefix.length())) {
            return Optional.empty();
        }
        try {
            return Optional.of(UUID.fromString(schemeIdUri.substring(prefix.length()).toLowerCase(Locale.ROOT)));
        } catch (IllegalArgumentException malformed) {
            return Optional.empty();
        }
    }

    /**
     * {@return the protection system specific header of the {@code cenc:pssh} element, or empty when the descriptor
     * holds none}
     */
    public Optional<ProtectionSystem> protectionSystem() {
        return Optional.ofNullable(protectionSystem);
    }

    @Override
    public boolean equals(Object other) {
        return other instanceof ContentProtection that && schemeIdUri.equals(that.schemeIdUri)
                && Objects.equals(value, that.value) && Arrays.equals(defaultKeyId, that.defaultKeyId)
                && Objects.equals(protectionSystem, that.protectionSystem);
    }

    @Override
    public int hashCode() {
        return Objects.hash(schemeIdUri, value, Arrays.hashCode(defaultKeyId), protectionSystem);
    }

    @Override
    public String toString() {
        return "ContentProtection[schemeIdUri=" + schemeIdUri + (value == null ? "" : ", value=" + value)
                + (defaultKeyId == null ? "" : ", defaultKeyId=" + HexFormat.of().formatHex(defaultKeyId))
                + (protectionSystem == null ? "" : ", protectionSystem=" + protectionSystem) + "]";
    }
}
