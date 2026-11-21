package com.github.auties00.smalt.video.av1;

import java.util.Arrays;
import java.util.HexFormat;
import java.util.Objects;

/**
 * Holds the data of one ITU-T T.35 metadata OBU of an AV1 stream ({@code METADATA_TYPE_ITUT_T35},
 * AV1 specification sections 5.8.2 and 6.7.2): a message registered by a country's T.35 terminal
 * provider, such as the ATSC A/53 closed captions (country code {@code 0xB5}, provider code
 * {@code 0x0031}, user identifier {@code GA94}) or HDR10+ dynamic metadata (country code
 * {@code 0xB5}, provider code {@code 0x003C}).
 *
 * <p>The payload holds the {@code itu_t_t35_payload_bytes} as coded, the terminal provider code
 * first, without the OBU's trailing bits. Instances are immutable and thread-safe: the payload is
 * copied in and out.
 *
 * @param countryCode the {@code itu_t_t35_country_code}, from 0 to 255; {@code 0xFF} when the
 * country is given by the extension byte
 * @param countryCodeExtension the {@code itu_t_t35_country_code_extension_byte}, from 0 to 255,
 * when {@code countryCode} is {@code 0xFF}; 0 otherwise
 * @param payload the payload bytes
 */
public record Av1ItutT35(int countryCode, int countryCodeExtension, byte[] payload) {
    /**
     * The country code that announces an extension byte.
     */
    public static final int EXTENDED_COUNTRY_CODE = 0xFF;

    /**
     * Validates the message and copies the payload.
     *
     * @throws IllegalArgumentException if a code is outside 0 to 255, or the extension byte is not
     * 0 while {@code countryCode} is not {@link #EXTENDED_COUNTRY_CODE}
     */
    public Av1ItutT35 {
        if (countryCode < 0 || countryCode > 255) {
            throw new IllegalArgumentException("country code outside 0 to 255: " + countryCode);
        }
        if (countryCodeExtension < 0 || countryCodeExtension > 255) {
            throw new IllegalArgumentException("country code extension outside 0 to 255: " + countryCodeExtension);
        }
        if (countryCode != EXTENDED_COUNTRY_CODE && countryCodeExtension != 0) {
            throw new IllegalArgumentException("country code extension " + countryCodeExtension
                    + " without the extended country code");
        }
        payload = Objects.requireNonNull(payload, "payload").clone();
    }

    /**
     * {@return a copy of the payload bytes}
     */
    @Override
    public byte[] payload() {
        return payload.clone();
    }

    /**
     * Compares messages by their codes and payload content.
     *
     * @param other the object to compare
     * @return {@code true} when the codes and payload bytes are equal
     */
    @Override
    public boolean equals(Object other) {
        return other instanceof Av1ItutT35 that && countryCode == that.countryCode
                && countryCodeExtension == that.countryCodeExtension && Arrays.equals(payload, that.payload);
    }

    /**
     * Returns a hash code consistent with {@link #equals(Object)}.
     *
     * @return the hash code
     */
    @Override
    public int hashCode() {
        return (countryCode * 257 + countryCodeExtension) * 31 + Arrays.hashCode(payload);
    }

    @Override
    public String toString() {
        return "Av1ItutT35[countryCode=" + countryCode + ", countryCodeExtension=" + countryCodeExtension
                + ", payload=" + HexFormat.of().formatHex(payload) + ']';
    }
}
