package com.github.auties00.smalt.container.hls;

import com.github.auties00.smalt.exception.MediaException;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalDouble;
import java.util.OptionalInt;
import java.util.OptionalLong;

/**
 * Describes a variant stream of an HLS master playlist: one {@code EXT-X-STREAM-INF} tag and the media playlist it
 * names (RFC 8216 clause 4.3.4.2), which {@link HlsDemuxerOptions.VariantSelector} chooses from and
 * {@link HlsDemuxer#variants()} lists.
 *
 * <p>Instances are immutable and thread-safe.
 *
 * @param uri the media playlist, resolved against the master playlist
 * @param bandwidth the {@code BANDWIDTH}, the peak bit rate in bits per second; 0 when the tag omits it
 * @param averageBandwidth the {@code AVERAGE-BANDWIDTH} in bits per second, when the tag gives it
 * @param codecs the formats of the {@code CODECS} attribute, such as {@code avc1.4d401f} and {@code mp4a.40.2}, in
 * order; empty when the tag omits it
 * @param width the width of the {@code RESOLUTION}, in pixels, when the tag gives it
 * @param height the height of the {@code RESOLUTION}, in pixels, when the tag gives it
 * @param frameRate the {@code FRAME-RATE}, when the tag gives it
 * @param audioGroup the {@code GROUP-ID} of the audio renditions it plays with ({@code AUDIO}), when it names one
 * @param videoGroup the {@code GROUP-ID} of the video renditions it plays with ({@code VIDEO}), when it names one
 * @param subtitlesGroup the {@code GROUP-ID} of the subtitle renditions it plays with ({@code SUBTITLES}), when it
 * names one
 * @param closedCaptionsGroup the {@code GROUP-ID} of its closed-caption renditions ({@code CLOSED-CAPTIONS}), when it
 * names one; empty for {@code NONE}
 * @param attributes every attribute of the tag, quoted strings unquoted, by name in tag order
 */
public record HlsVariant(String uri, long bandwidth, OptionalLong averageBandwidth, List<String> codecs,
                         OptionalInt width, OptionalInt height, OptionalDouble frameRate, Optional<String> audioGroup,
                         Optional<String> videoGroup, Optional<String> subtitlesGroup,
                         Optional<String> closedCaptionsGroup, Map<String, String> attributes) {
    /**
     * Validates the variant.
     *
     * @throws NullPointerException if an element of {@code codecs}, or a key or value of {@code attributes}, is
     * {@code null}
     * @throws IllegalArgumentException if {@code bandwidth}, {@code averageBandwidth}, {@code width},
     * {@code height} or {@code frameRate} is negative
     */
    public HlsVariant {
        Objects.requireNonNull(uri, "uri");
        Objects.requireNonNull(averageBandwidth, "averageBandwidth");
        Objects.requireNonNull(width, "width");
        Objects.requireNonNull(height, "height");
        Objects.requireNonNull(frameRate, "frameRate");
        Objects.requireNonNull(audioGroup, "audioGroup");
        Objects.requireNonNull(videoGroup, "videoGroup");
        Objects.requireNonNull(subtitlesGroup, "subtitlesGroup");
        Objects.requireNonNull(closedCaptionsGroup, "closedCaptionsGroup");
        codecs = List.copyOf(codecs);
        attributes = Collections.unmodifiableMap(new LinkedHashMap<>(attributes));
        for (var entry : attributes.entrySet()) {
            Objects.requireNonNull(entry.getKey(), "attribute name");
            Objects.requireNonNull(entry.getValue(), "attribute value");
        }
        if (bandwidth < 0 || averageBandwidth.orElse(0) < 0 || width.orElse(0) < 0 || height.orElse(0) < 0
                || !(frameRate.orElse(0) >= 0)) {
            throw new IllegalArgumentException("a negative variant bandwidth, resolution or frame rate");
        }
    }

    /**
     * Describes the variant of an {@code EXT-X-STREAM-INF} tag.
     *
     * @param variant the tag's media playlist and attributes
     * @return the variant
     * @throws MediaException.Malformed if a numeric attribute or the resolution is malformed
     */
    static HlsVariant of(HlsPlaylist.Variant variant) throws MediaException.Malformed {
        var attributes = variant.attributes();
        var bandwidth = attributes.containsKey("BANDWIDTH") ? number(attributes.get("BANDWIDTH"), "BANDWIDTH") : 0;
        var average = attributes.containsKey("AVERAGE-BANDWIDTH")
                ? OptionalLong.of(number(attributes.get("AVERAGE-BANDWIDTH"), "AVERAGE-BANDWIDTH"))
                : OptionalLong.empty();
        var codecs = new ArrayList<String>();
        for (var codec : attributes.getOrDefault("CODECS", "").split(",")) {
            if (!codec.isBlank()) {
                codecs.add(codec.strip());
            }
        }
        var width = OptionalInt.empty();
        var height = OptionalInt.empty();
        var resolution = attributes.get("RESOLUTION");
        if (resolution != null) {
            var cross = resolution.indexOf('x');
            if (cross < 0) {
                throw new MediaException.Malformed("an EXT-X-STREAM-INF RESOLUTION " + resolution);
            }
            width = OptionalInt.of(Math.toIntExact(Math.min(Integer.MAX_VALUE,
                    number(resolution.substring(0, cross), "RESOLUTION"))));
            height = OptionalInt.of(Math.toIntExact(Math.min(Integer.MAX_VALUE,
                    number(resolution.substring(cross + 1), "RESOLUTION"))));
        }
        var frameRate = OptionalDouble.empty();
        var rate = attributes.get("FRAME-RATE");
        if (rate != null) {
            try {
                var value = Double.parseDouble(rate.strip());
                if (!(value >= 0) || Double.isInfinite(value)) {
                    throw new NumberFormatException(rate);
                }
                frameRate = OptionalDouble.of(value);
            } catch (NumberFormatException exception) {
                throw new MediaException.Malformed("an EXT-X-STREAM-INF FRAME-RATE " + rate);
            }
        }
        var captions = Optional.ofNullable(attributes.get("CLOSED-CAPTIONS")).filter(group -> !group.equals("NONE"));
        return new HlsVariant(variant.uri(), bandwidth, average, codecs, width, height, frameRate,
                Optional.ofNullable(attributes.get("AUDIO")), Optional.ofNullable(attributes.get("VIDEO")),
                Optional.ofNullable(attributes.get("SUBTITLES")), captions, attributes);
    }

    /**
     * Returns the group of renditions of one type the variant plays with.
     *
     * @param type the {@code TYPE} of the renditions: {@code AUDIO}, {@code VIDEO}, {@code SUBTITLES} or
     * {@code CLOSED-CAPTIONS}
     * @return the group identifier, or empty when the variant names no group of that type
     */
    Optional<String> group(String type) {
        return switch (type) {
            case "AUDIO" -> audioGroup;
            case "VIDEO" -> videoGroup;
            case "SUBTITLES" -> subtitlesGroup;
            case "CLOSED-CAPTIONS" -> closedCaptionsGroup;
            default -> Optional.empty();
        };
    }

    /**
     * Parses a decimal integer attribute.
     *
     * @param text the decimal text
     * @param what the attribute, for the message
     * @return the number
     * @throws MediaException.Malformed if it is not a non-negative decimal integer
     */
    private static long number(String text, String what) throws MediaException.Malformed {
        try {
            var value = Long.parseLong(text.strip());
            if (value < 0) {
                throw new NumberFormatException(text);
            }
            return value;
        } catch (NumberFormatException exception) {
            throw new MediaException.Malformed("an EXT-X-STREAM-INF " + what + " " + text);
        }
    }
}
