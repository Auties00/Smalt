package com.github.auties00.smalt.container.packaging;

import java.net.URI;
import java.net.URISyntaxException;
import java.util.Objects;

/**
 * Describes an HTTP time source of a dynamic DASH manifest: a URL that players request to set their clock to the
 * clock the presentation is produced on, which the manifest names in a {@code UTCTiming} element (ISO/IEC 23009-1
 * clauses 5.8.4.11 and 5.8.5.7, DASH-IF IOP clause 4.7). The server at the URL answers a {@code GET} with the current
 * time as the body, in the form the scheme names; serving it is up to the application.
 *
 * <p>Instances are immutable and thread-safe.
 *
 * @param scheme the form of the time the URL returns
 * @param uri the URL of the time server: an absolute {@code http} or {@code https} URI with a host
 */
public record TimeSource(Scheme scheme, String uri) {
    /**
     * Enumerates the forms of the time a time server returns, each a {@code UTCTiming} scheme that the DASH-IF
     * low-latency profile allows and whose time a {@code ProducerReferenceTime}'s {@code wallClockTime} is written in
     * as an {@code xs:dateTime}.
     */
    public enum Scheme {
        /**
         * An {@code xs:dateTime} ({@code urn:mpeg:dash:utc:http-xsdate:2014}), such as
         * {@code 2026-01-01T00:00:00.000Z}.
         */
        HTTP_XSDATE("urn:mpeg:dash:utc:http-xsdate:2014"),

        /**
         * An ISO 8601 date and time ({@code urn:mpeg:dash:utc:http-iso:2014}), such as
         * {@code 2026-01-01T00:00:00.000Z}.
         */
        HTTP_ISO("urn:mpeg:dash:utc:http-iso:2014");

        private final String schemeIdUri;

        Scheme(String schemeIdUri) {
            this.schemeIdUri = schemeIdUri;
        }

        /**
         * {@return the {@code schemeIdUri} of the {@code UTCTiming} element}
         */
        String schemeIdUri() {
            return schemeIdUri;
        }
    }

    /**
     * Validates the time source.
     *
     * @throws IllegalArgumentException if the URI does not parse as a URI, is relative or opaque, has a scheme other
     * than {@code http} and {@code https}, or has no host
     */
    public TimeSource {
        Objects.requireNonNull(scheme, "scheme");
        Objects.requireNonNull(uri, "uri");
        URI parsed;
        try {
            parsed = new URI(uri);
        } catch (URISyntaxException exception) {
            throw new IllegalArgumentException("the time source URI is not a URI: " + exception.getMessage(),
                    exception);
        }
        var protocol = parsed.getScheme();
        if (protocol == null || parsed.isOpaque() || !protocol.equalsIgnoreCase("http")
                && !protocol.equalsIgnoreCase("https") || parsed.getHost() == null) {
            throw new IllegalArgumentException("the time source URI is not an absolute http or https URI with a "
                    + "host: " + uri);
        }
    }
}
