package com.github.auties00.smalt.container.packaging;

import java.util.Objects;
import java.util.Optional;

/**
 * Describes one item of session data of an HLS master playlist ({@code EXT-X-SESSION-DATA}, rfc8216bis clause
 * 4.4.6.4): data players read before they play, such as a title, or the URI of a JSON document with more about the
 * presentation, identified by a data identifier and optionally a language.
 *
 * <p>Instances are immutable and thread-safe.
 *
 * @param dataId the {@code DATA-ID}, by convention a reverse DNS name such as {@code com.example.movie.title}
 * @param value the {@code VALUE}, or empty when the data is at {@code uri}
 * @param uri the {@code URI} of the data, or empty when the data is the {@code value}
 * @param format the format of the data at {@code uri} ({@code FORMAT}); {@link Format#JSON} for a value, which has
 * none
 * @param language the {@code LANGUAGE} of the data, an RFC 5646 tag, or empty for none
 */
public record SessionData(String dataId, Optional<String> value, Optional<String> uri, Format format,
                          Optional<String> language) {
    /**
     * Enumerates the formats of the data a session data URI names.
     */
    public enum Format {
        /**
         * A JSON document, the default.
         */
        JSON,

        /**
         * Raw bytes, which the {@code DATA-ID} gives a meaning.
         */
        RAW
    }

    /**
     * Validates the session data.
     *
     * @throws IllegalArgumentException if the data identifier is empty, there is not exactly one of a value and a URI,
     * a value is given with the {@link Format#RAW} format, the language is not an RFC 5646 tag, or a string holds a
     * double quote or a line break, which a quoted playlist attribute cannot hold
     */
    public SessionData {
        Objects.requireNonNull(dataId, "dataId");
        Objects.requireNonNull(value, "value");
        Objects.requireNonNull(uri, "uri");
        Objects.requireNonNull(format, "format");
        Objects.requireNonNull(language, "language");
        if (dataId.isEmpty()) {
            throw new IllegalArgumentException("an empty session data identifier");
        }
        if (value.isPresent() == uri.isPresent()) {
            throw new IllegalArgumentException("session data " + dataId + " needs exactly one of a value and a URI");
        }
        if (value.isPresent() && format != Format.JSON) {
            throw new IllegalArgumentException("session data " + dataId + " of a value has no format");
        }
        if (language.isPresent() && !language.get().matches("[A-Za-z]{2,8}(-[A-Za-z0-9]{1,8})*")) {
            throw new IllegalArgumentException("language \"" + language.get() + "\" is not an RFC 5646 tag");
        }
        for (var string : new String[]{dataId, value.orElse(""), uri.orElse("")}) {
            if (string.indexOf('"') >= 0 || string.indexOf('\n') >= 0 || string.indexOf('\r') >= 0) {
                throw new IllegalArgumentException("session data " + dataId + " holds a double quote or a line break");
            }
        }
    }

    /**
     * Returns session data of a value.
     *
     * @param dataId the data identifier
     * @param value the text the item carries
     * @return the session data, without a language
     * @throws IllegalArgumentException as the canonical constructor does
     */
    public static SessionData ofValue(String dataId, String value) {
        return new SessionData(dataId, Optional.of(value), Optional.empty(), Format.JSON, Optional.empty());
    }

    /**
     * Returns session data at a URI.
     *
     * @param dataId the data identifier
     * @param uri the URI of the data, absolute or relative to the master playlist
     * @param format the format of the data
     * @return the session data, without a language
     * @throws IllegalArgumentException as the canonical constructor does
     */
    public static SessionData ofUri(String dataId, String uri, Format format) {
        return new SessionData(dataId, Optional.empty(), Optional.of(uri), format, Optional.empty());
    }

    /**
     * Returns this session data with a language.
     *
     * @param language the RFC 5646 language tag
     * @return the session data
     * @throws IllegalArgumentException if the language is not an RFC 5646 tag
     */
    public SessionData withLanguage(String language) {
        return new SessionData(dataId, value, uri, format, Optional.of(language));
    }
}
