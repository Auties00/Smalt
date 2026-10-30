package com.github.auties00.smalt.container.hls;

import java.time.Duration;
import java.time.Instant;
import java.util.Collections;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalLong;

/**
 * Describes a date range of an HLS media playlist ({@code EXT-X-DATERANGE}, RFC 8216 clause 4.3.2.7): a span of
 * wall-clock time with attributes, such as an advertisement break signalled by SCTE-35 splice information or an
 * interstitial ({@code CLASS="com.apple.hls.interstitial"}). {@link HlsDemuxer#dateRanges()} lists them.
 *
 * <p>The tags of one {@code ID} describe one range, whose attributes are the union of theirs (a later tag adds an
 * {@code END-DATE} or the {@code SCTE35-IN} of a break that has ended, for instance); a range with
 * {@code END-ON-NEXT=YES} ends where the next range of its {@code CLASS} starts.
 *
 * <p>Instances are immutable and thread-safe; the SCTE-35 data is copied out.
 */
public final class HlsDateRange {
    private final String id;
    private final Instant startDate;
    private final Instant endDate;
    private final long timeMicros;
    private final Map<String, String> attributes;

    /**
     * Describes a date range.
     *
     * @param id the {@code ID}
     * @param startDate the {@code START-DATE}
     * @param endDate the end: the {@code END-DATE}, the start date plus the {@code DURATION}, or the start of the
     * next range of the class for {@code END-ON-NEXT=YES}; {@code null} when unknown
     * @param timeMicros the time of the start, or {@link Long#MIN_VALUE} when no segment is dated
     * @param attributes every attribute, by name in tag order
     */
    HlsDateRange(String id, Instant startDate, Instant endDate, long timeMicros, Map<String, String> attributes) {
        this.id = Objects.requireNonNull(id, "id");
        this.startDate = Objects.requireNonNull(startDate, "startDate");
        this.endDate = endDate;
        this.timeMicros = timeMicros;
        this.attributes = Collections.unmodifiableMap(new LinkedHashMap<>(attributes));
    }

    /**
     * {@return the {@code ID} that names the range in its playlist}
     */
    public String id() {
        return id;
    }

    /**
     * {@return the {@code CLASS}, which defines the meaning of the client attributes, or empty when the range has
     * none}
     */
    public Optional<String> rangeClass() {
        return Optional.ofNullable(attributes.get("CLASS"));
    }

    /**
     * {@return the {@code START-DATE}, when the range starts}
     */
    public Instant startDate() {
        return startDate;
    }

    /**
     * {@return when the range ends: its {@code END-DATE}, its start plus its {@code DURATION}, or for
     * {@code END-ON-NEXT=YES} the start of the next range of its class; empty while it is not known}
     */
    public Optional<Instant> endDate() {
        return Optional.ofNullable(endDate);
    }

    /**
     * {@return the {@code DURATION}, or empty when the range declares none}
     */
    public Optional<Duration> duration() {
        return seconds("DURATION");
    }

    /**
     * {@return the {@code PLANNED-DURATION}, the expected duration of a range whose end is not known yet, or empty
     * when the range declares none}
     */
    public Optional<Duration> plannedDuration() {
        return seconds("PLANNED-DURATION");
    }

    /**
     * {@return whether the range ends where the next range of its class starts ({@code END-ON-NEXT=YES})}
     */
    public boolean endsOnNext() {
        return "YES".equals(attributes.get("END-ON-NEXT"));
    }

    /**
     * {@return the SCTE-35 {@code splice_info_section} of the {@code SCTE35-CMD} attribute, a copy, or empty}
     */
    public Optional<byte[]> scte35Command() {
        return hex("SCTE35-CMD");
    }

    /**
     * {@return the SCTE-35 {@code splice_info_section} that starts the break ({@code SCTE35-OUT}), a copy, or
     * empty}
     */
    public Optional<byte[]> scte35Out() {
        return hex("SCTE35-OUT");
    }

    /**
     * {@return the SCTE-35 {@code splice_info_section} that ends the break ({@code SCTE35-IN}), a copy, or empty}
     */
    public Optional<byte[]> scte35In() {
        return hex("SCTE35-IN");
    }

    /**
     * {@return the client-defined attributes, those whose name starts with {@code X-}, quoted strings unquoted, by
     * name in tag order}
     */
    public Map<String, String> clientAttributes() {
        var client = new LinkedHashMap<String, String>();
        for (var entry : attributes.entrySet()) {
            if (entry.getKey().startsWith("X-")) {
                client.put(entry.getKey(), entry.getValue());
            }
        }
        return Collections.unmodifiableMap(client);
    }

    /**
     * {@return every attribute of the range, quoted strings unquoted, by name in tag order}
     */
    public Map<String, String> attributes() {
        return attributes;
    }

    /**
     * {@return where the range starts on the timeline of the media playlist that carries it, in microseconds from
     * the start of the first segment the demuxer reads from that playlist, mapped by the
     * {@code EXT-X-PROGRAM-DATE-TIME} of the dated segment that starts last at or before it (or else of the first
     * dated segment); empty when the playlist dates no segment}
     *
     * <p>The first segment of a transport stream presentation is read from presentation time zero, so the time is
     * then close to the range's presentation time.
     */
    public OptionalLong timeMicros() {
        return timeMicros == Long.MIN_VALUE ? OptionalLong.empty() : OptionalLong.of(timeMicros);
    }

    /**
     * Returns a duration attribute.
     *
     * @param name the attribute
     * @return the duration, or empty when the range has none or it is not a decimal number of seconds
     */
    private Optional<Duration> seconds(String name) {
        var value = attributes.get(name);
        if (value == null) {
            return Optional.empty();
        }
        try {
            var seconds = Double.parseDouble(value.strip());
            if (!(seconds >= 0) || seconds > 1e12) {
                return Optional.empty();
            }
            return Optional.of(Duration.ofNanos(Math.round(seconds * 1e9)));
        } catch (NumberFormatException exception) {
            return Optional.empty();
        }
    }

    /**
     * Returns a hexadecimal-sequence attribute.
     *
     * @param name the attribute
     * @return the bytes, or empty when the range has none or it is not a hexadecimal sequence
     */
    private Optional<byte[]> hex(String name) {
        var value = attributes.get(name);
        if (value == null || !value.matches("0[xX][0-9a-fA-F]+")) {
            return Optional.empty();
        }
        var digits = value.substring(2);
        return Optional.of(HexFormat.of().parseHex(digits.length() % 2 == 0 ? digits : "0" + digits));
    }

    @Override
    public boolean equals(Object other) {
        return other instanceof HlsDateRange that && id.equals(that.id) && startDate.equals(that.startDate)
                && Objects.equals(endDate, that.endDate) && timeMicros == that.timeMicros
                && attributes.equals(that.attributes);
    }

    @Override
    public int hashCode() {
        return Objects.hash(id, startDate, endDate, timeMicros, attributes);
    }

    @Override
    public String toString() {
        return "HlsDateRange[id=" + id + ", start=" + startDate + (endDate == null ? "" : ", end=" + endDate)
                + rangeClass().map(value -> ", class=" + value).orElse("") + "]";
    }
}
