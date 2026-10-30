package com.github.auties00.smalt.container.packaging;

import java.util.Objects;
import java.util.Optional;

/**
 * Describes one closed-caption service a variant's video carries in its bitstream (ATSC A/53 caption data: the SEI
 * messages of H.264 and HEVC, the user data of MPEG-2 video, the metadata OBUs of AV1), which the manifests signal so
 * that players offer it: a CEA-608 channel ({@code CC1} to {@code CC4}) or a CEA-708 service ({@code SERVICE1} to
 * {@code SERVICE63}).
 *
 * <p>The HLS master playlist lists each service of a variant as an {@code EXT-X-MEDIA} rendition of
 * {@code TYPE=CLOSED-CAPTIONS} with its {@code INSTREAM-ID} (RFC 8216 clause 4.3.4.1), in a closed-caption group the
 * variant's {@code CLOSED-CAPTIONS} attribute names; the DASH manifest declares them in the video adaptation set with
 * the {@code Accessibility} descriptors of ANSI/SCTE 214-1 clause 7.2.3 ({@code urn:scte:dash:cc:cea-608:2015} and
 * {@code urn:scte:dash:cc:cea-708:2015}). {@link Rendition.Builder#closedCaptions(java.util.List)} declares them;
 * the packager copies the caption data with the video, untouched.
 *
 * <p>Instances are immutable and thread-safe.
 */
public final class ClosedCaptionService {
    /**
     * Enumerates the caption standards.
     */
    public enum Standard {
        /**
         * CEA-608 (line 21) captions, channels 1 to 4.
         */
        CEA_608,

        /**
         * CEA-708 (DTVCC) captions, services 1 to 63.
         */
        CEA_708
    }

    private final Standard standard;
    private final int number;
    private final String language;
    private final String label;
    private final boolean defaultService;

    private ClosedCaptionService(Standard standard, int number, String language, String label,
                                 boolean defaultService) {
        this.standard = standard;
        this.number = number;
        this.language = language;
        this.label = label;
        this.defaultService = defaultService;
    }

    /**
     * Returns a CEA-608 channel.
     *
     * @param channel the channel, 1 to 4 ({@code CC1} to {@code CC4})
     * @return the service, without a language or a label
     * @throws IllegalArgumentException if the channel is not 1 to 4
     */
    public static ClosedCaptionService cea608(int channel) {
        if (channel < 1 || channel > 4) {
            throw new IllegalArgumentException("a CEA-608 channel is 1 to 4: " + channel);
        }
        return new ClosedCaptionService(Standard.CEA_608, channel, null, null, false);
    }

    /**
     * Returns a CEA-708 service.
     *
     * @param service the service number, 1 to 63 ({@code SERVICE1} to {@code SERVICE63})
     * @return the service, without a language or a label
     * @throws IllegalArgumentException if the service number is not 1 to 63
     */
    public static ClosedCaptionService cea708(int service) {
        if (service < 1 || service > 63) {
            throw new IllegalArgumentException("a CEA-708 service is 1 to 63: " + service);
        }
        return new ClosedCaptionService(Standard.CEA_708, service, null, null, false);
    }

    /**
     * Returns this service with a language.
     *
     * @param language the language of the captions, an RFC 5646 tag such as {@code en} or {@code es-MX}, or an ISO
     * 639-2 code such as {@code eng}, which the manifests declare as its RFC 5646 tag
     * @return the service
     * @throws IllegalArgumentException if the language is not letters, digits and hyphens
     */
    public ClosedCaptionService withLanguage(String language) {
        Objects.requireNonNull(language, "language");
        if (!language.matches("[A-Za-z]{2,8}(-[A-Za-z0-9]{1,8})*")) {
            throw new IllegalArgumentException("language \"" + language + "\" is not a language tag");
        }
        return new ClosedCaptionService(standard, number, language, label, defaultService);
    }

    /**
     * Returns this service with a label.
     *
     * @param label the name players show (the HLS {@code NAME}), not empty, without double quotes, line breaks,
     * commas, semicolons or equals signs, which the DASH descriptor value cannot hold
     * @return the service
     * @throws IllegalArgumentException if the label is empty or holds one of those characters
     */
    public ClosedCaptionService withLabel(String label) {
        Objects.requireNonNull(label, "label");
        if (label.isBlank() || label.chars().anyMatch(character -> "\"\r\n,;=".indexOf(character) >= 0)) {
            throw new IllegalArgumentException("label \"" + label + "\" is empty or holds a quote, a line break, a "
                    + "comma, a semicolon or an equals sign");
        }
        return new ClosedCaptionService(standard, number, language, label, defaultService);
    }

    /**
     * Returns this service marked as the one players show without a user preference ({@code DEFAULT=YES}); at most
     * one service of a variant is.
     *
     * @return the service
     */
    public ClosedCaptionService asDefault() {
        return new ClosedCaptionService(standard, number, language, label, true);
    }

    /**
     * {@return the caption standard}
     */
    public Standard standard() {
        return standard;
    }

    /**
     * {@return the CEA-608 channel (1 to 4) or the CEA-708 service number (1 to 63)}
     */
    public int number() {
        return number;
    }

    /**
     * {@return the HLS {@code INSTREAM-ID} of the service: {@code CC1} to {@code CC4}, or {@code SERVICE1} to
     * {@code SERVICE63}}
     */
    public String instreamId() {
        return (standard == Standard.CEA_608 ? "CC" : "SERVICE") + number;
    }

    /**
     * {@return the language of the captions, or empty for none}
     */
    public Optional<String> language() {
        return Optional.ofNullable(language);
    }

    /**
     * {@return the name players show, or empty for the {@link #instreamId()}}
     */
    public Optional<String> label() {
        return Optional.ofNullable(label);
    }

    /**
     * {@return whether players show the service without a user preference; {@code false} by default}
     */
    public boolean isDefault() {
        return defaultService;
    }

    @Override
    public boolean equals(Object other) {
        return other instanceof ClosedCaptionService that && standard == that.standard && number == that.number
                && Objects.equals(language, that.language) && Objects.equals(label, that.label)
                && defaultService == that.defaultService;
    }

    @Override
    public int hashCode() {
        return Objects.hash(standard, number, language, label, defaultService);
    }

    @Override
    public String toString() {
        return "ClosedCaptionService[" + instreamId() + (language == null ? "" : ", language=" + language)
                + (label == null ? "" : ", label=" + label) + (defaultService ? ", default" : "") + "]";
    }
}
