package com.github.auties00.smalt.container.dash;

import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalDouble;
import java.util.OptionalInt;

/**
 * Describes a representation of a DASH manifest (ISO/IEC 23009-1 clause 5.3.5), with the attributes it inherits from
 * its adaptation set, which {@link DashDemuxerOptions.RepresentationSelector} chooses from and
 * {@link DashDemuxer#representations()} lists.
 *
 * <p>Instances are immutable and thread-safe.
 *
 * @param periodId the {@code id} of its period, or empty when the period has none
 * @param adaptationSetId the {@code id} of its adaptation set, or empty when the set has none
 * @param id its {@code id}
 * @param contentType the kind of media: the adaptation set's {@code contentType}, or else the type of the MIME type
 * ({@code video}, {@code audio}, {@code text} for subtitle formats, {@code image}), or empty when neither says
 * @param mimeType its {@code mimeType}, or its adaptation set's, lower case; empty when undeclared
 * @param codecs the formats of its {@code codecs} attribute, or its adaptation set's, such as {@code avc1.4d401f},
 * in order; empty when undeclared
 * @param bandwidth its {@code bandwidth}, in bits per second; 0 when undeclared
 * @param width its {@code width}, or its adaptation set's, in pixels, when declared
 * @param height its {@code height}, or its adaptation set's, in pixels, when declared
 * @param frameRate its {@code frameRate}, or its adaptation set's, in frames per second, when declared
 * @param language its {@code lang}, or its adaptation set's, when declared
 * @param inbandEventSchemes the {@code schemeIdUri} of each {@code InbandEventStream} of its adaptation set and
 * itself (clause 5.10.3.2), the events its segments may carry in event message boxes, in document order
 */
public record DashRepresentation(Optional<String> periodId, Optional<String> adaptationSetId, String id,
                                 String contentType, String mimeType, List<String> codecs, long bandwidth,
                                 OptionalInt width, OptionalInt height, OptionalDouble frameRate,
                                 Optional<String> language, List<String> inbandEventSchemes) {
    /**
     * Validates the representation.
     *
     * @throws NullPointerException if an element of {@code codecs} or {@code inbandEventSchemes} is {@code null}
     * @throws IllegalArgumentException if {@code bandwidth}, {@code width}, {@code height} or {@code frameRate} is
     * negative
     */
    public DashRepresentation {
        Objects.requireNonNull(periodId, "periodId");
        Objects.requireNonNull(adaptationSetId, "adaptationSetId");
        Objects.requireNonNull(id, "id");
        Objects.requireNonNull(contentType, "contentType");
        Objects.requireNonNull(mimeType, "mimeType");
        Objects.requireNonNull(width, "width");
        Objects.requireNonNull(height, "height");
        Objects.requireNonNull(frameRate, "frameRate");
        Objects.requireNonNull(language, "language");
        codecs = List.copyOf(codecs);
        inbandEventSchemes = List.copyOf(inbandEventSchemes);
        if (bandwidth < 0 || width.orElse(0) < 0 || height.orElse(0) < 0 || !(frameRate.orElse(0) >= 0)) {
            throw new IllegalArgumentException("a negative representation bandwidth, size or frame rate");
        }
    }
}
