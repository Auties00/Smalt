package com.github.auties00.smalt.container;

import com.github.auties00.smalt.track.Rational;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Objects;

/**
 * Describes one timed event of a streaming presentation: the payload of a DASH event message box ({@code emsg},
 * ISO/IEC 23009-1 clause 5.10.3.3, carried in CMAF fragments as ISO/IEC 23000-19 clause 7.4.5 describes) or of an
 * {@code Event} of an MPD {@code EventStream} (clause 5.10.2). A scheme, named by a URI and refined by a value,
 * defines what the message means: SCTE-35 splice information ({@code urn:scte:scte35:2013:bin}), ID3 timed metadata
 * ({@code https://aomedia.org/emsg/ID3}), DASH callbacks ({@code urn:mpeg:dash:event:callback:2015}) and so on.
 *
 * <p>The event starts at a presentation time on the media timeline, counted in ticks of its own timescale, and lasts
 * a duration in the same ticks, {@link #UNKNOWN_DURATION} when it is not known. An event message box of version 1
 * states that time directly; one of version 0 states it relative to the earliest presentation time of the segment
 * that holds it, which {@link #parse(byte[], long, long)} resolves, so an event read from either version describes
 * the same instant.
 *
 * <p>Instances are immutable and thread-safe; the message data is copied in and out.
 */
public final class EventMessage {
    /**
     * The duration of an event whose end is not known: {@code 0xFFFFFFFF}, as the {@code emsg} box declares it.
     */
    public static final long UNKNOWN_DURATION = 0xFFFFFFFFL;

    /**
     * The four-character type of the box, {@code emsg}.
     */
    private static final int EMSG = 0x656D7367;

    /**
     * The largest value of a 32-bit field.
     */
    private static final long MAX_U32 = 0xFFFFFFFFL;

    private final String schemeIdUri;
    private final String value;
    private final long timescale;
    private final long presentationTime;
    private final long duration;
    private final long id;
    private final byte[] messageData;

    private EventMessage(String schemeIdUri, String value, long timescale, long presentationTime, long duration,
                         long id, byte[] messageData) {
        this.schemeIdUri = schemeIdUri;
        this.value = value;
        this.timescale = timescale;
        this.presentationTime = presentationTime;
        this.duration = duration;
        this.id = id;
        this.messageData = messageData;
    }

    /**
     * Returns an event.
     *
     * @param schemeIdUri the URI of the scheme that defines the message, not empty
     * @param value the value that refines the scheme, empty for none
     * @param timescale the ticks per second of the presentation time and duration, from 1 to {@code 2^32 - 1}
     * @param presentationTime the presentation time of the event on the media timeline, in ticks, not negative
     * @param duration the duration of the event in ticks, from 0 to {@code 2^32 - 2}, or {@link #UNKNOWN_DURATION}
     * @param id the identifier of the event, unique among the events of the scheme and value, from 0 to
     * {@code 2^32 - 1}
     * @param messageData the message, copied; empty for none
     * @return the event
     * @throws IllegalArgumentException if a string holds a NUL character, the scheme is empty, or a number is out
     * of its range
     */
    public static EventMessage of(String schemeIdUri, String value, long timescale, long presentationTime,
                                  long duration, long id, byte[] messageData) {
        Objects.requireNonNull(schemeIdUri, "schemeIdUri");
        Objects.requireNonNull(value, "value");
        Objects.requireNonNull(messageData, "messageData");
        if (schemeIdUri.isEmpty()) {
            throw new IllegalArgumentException("an event needs a scheme URI");
        }
        if (schemeIdUri.indexOf('\0') >= 0 || value.indexOf('\0') >= 0) {
            throw new IllegalArgumentException("an event scheme URI or value holds a NUL character");
        }
        if (timescale <= 0 || timescale > MAX_U32) {
            throw new IllegalArgumentException("event timescale " + timescale);
        }
        if (presentationTime < 0) {
            throw new IllegalArgumentException("event presentation time " + presentationTime);
        }
        if (duration < 0 || duration > MAX_U32) {
            throw new IllegalArgumentException("event duration " + duration);
        }
        if (id < 0 || id > MAX_U32) {
            throw new IllegalArgumentException("event identifier " + id);
        }
        return new EventMessage(schemeIdUri, value, timescale, presentationTime, duration, id, messageData.clone());
    }

    /**
     * Parses a whole {@code emsg} box, with its 32-bit size and type.
     *
     * <p>A version 1 box states the presentation time of its event; a version 0 box states it relative to the
     * earliest presentation time of its segment, given here in ticks of its own timescale (for example the
     * {@code earliest_presentation_time} and {@code timescale} of the segment's {@code sidx}, or the presentation
     * time of the first sample of the movie fragment that follows), and rescaled to the timescale of the box with
     * rounding to nearest.
     *
     * @param box the box bytes, not modified
     * @param segmentStart the earliest presentation time of the segment, in ticks of {@code segmentTimescale}, not
     * negative; ignored for a version 1 box
     * @param segmentTimescale the ticks per second of {@code segmentStart}, positive
     * @return the event
     * @throws IllegalArgumentException if the bytes are not one whole {@code emsg} box of version 0 or 1, a string
     * is not terminated, the timescale is zero, or the presentation time of a version 1 box does not fit a signed
     * 64-bit value
     */
    public static EventMessage parse(byte[] box, long segmentStart, long segmentTimescale) {
        if (box.length < 8 || readInt(box, 0) != box.length || readInt(box, 4) != EMSG) {
            throw new IllegalArgumentException("not a whole emsg box");
        }
        return parsePayload(box, 8, box.length, segmentStart, segmentTimescale);
    }

    /**
     * Parses the payload of an {@code emsg} box, from its version and flags.
     *
     * @param bytes the array holding the payload, not modified
     * @param from the index of the version byte
     * @param to the index just past the payload
     * @param segmentStart the earliest presentation time of the segment, in ticks of {@code segmentTimescale}
     * @param segmentTimescale the ticks per second of {@code segmentStart}
     * @return the event
     * @throws IllegalArgumentException if the payload is malformed
     */
    private static EventMessage parsePayload(byte[] bytes, int from, int to, long segmentStart,
                                            long segmentTimescale) {
        Objects.checkFromToIndex(from, to, bytes.length);
        if (segmentStart < 0 || segmentTimescale <= 0) {
            throw new IllegalArgumentException("segment start " + segmentStart + " at timescale " + segmentTimescale);
        }
        if (to - from < 4) {
            throw new IllegalArgumentException("a truncated emsg box");
        }
        var version = bytes[from] & 0xFF;
        var at = from + 4;
        String scheme;
        String value;
        long timescale;
        long time;
        long duration;
        long id;
        switch (version) {
            case 0 -> {
                var schemeEnd = terminator(bytes, at, to);
                scheme = new String(bytes, at, schemeEnd - at, StandardCharsets.UTF_8);
                at = schemeEnd + 1;
                var valueEnd = terminator(bytes, at, to);
                value = new String(bytes, at, valueEnd - at, StandardCharsets.UTF_8);
                at = valueEnd + 1;
                if (to - at < 16) {
                    throw new IllegalArgumentException("a truncated emsg box");
                }
                timescale = readInt(bytes, at) & MAX_U32;
                var delta = readInt(bytes, at + 4) & MAX_U32;
                duration = readInt(bytes, at + 8) & MAX_U32;
                id = readInt(bytes, at + 12) & MAX_U32;
                at += 16;
                if (timescale == 0) {
                    throw new IllegalArgumentException("an emsg box of timescale 0");
                }
                var start = Rational.timeBaseOf(segmentTimescale).rescale(segmentStart, Rational.timeBaseOf(timescale));
                time = Math.addExact(start, delta);
            }
            case 1 -> {
                if (to - at < 20) {
                    throw new IllegalArgumentException("a truncated emsg box");
                }
                timescale = readInt(bytes, at) & MAX_U32;
                time = ByteBuffer.wrap(bytes, at + 4, 8).getLong();
                duration = readInt(bytes, at + 12) & MAX_U32;
                id = readInt(bytes, at + 16) & MAX_U32;
                at += 20;
                var schemeEnd = terminator(bytes, at, to);
                scheme = new String(bytes, at, schemeEnd - at, StandardCharsets.UTF_8);
                at = schemeEnd + 1;
                var valueEnd = terminator(bytes, at, to);
                value = new String(bytes, at, valueEnd - at, StandardCharsets.UTF_8);
                at = valueEnd + 1;
                if (timescale == 0) {
                    throw new IllegalArgumentException("an emsg box of timescale 0");
                }
                if (time < 0) {
                    throw new IllegalArgumentException("an emsg presentation time beyond 2^63 - 1");
                }
            }
            default -> throw new IllegalArgumentException("emsg version " + version);
        }
        if (scheme.isEmpty()) {
            throw new IllegalArgumentException("an emsg box without a scheme URI");
        }
        return new EventMessage(scheme, value, timescale, time, duration, id, Arrays.copyOfRange(bytes, at, to));
    }

    /**
     * Returns the index of the NUL byte that ends a string.
     *
     * @param bytes the box bytes
     * @param from the index of the first byte of the string
     * @param to the index just past the payload
     * @return the index of the terminator
     * @throws IllegalArgumentException if the string is not terminated before {@code to}
     */
    private static int terminator(byte[] bytes, int from, int to) {
        for (var index = from; index < to; index++) {
            if (bytes[index] == 0) {
                return index;
            }
        }
        throw new IllegalArgumentException("an emsg string without its terminator");
    }

    /**
     * {@return the URI of the scheme that defines the message}
     */
    public String schemeIdUri() {
        return schemeIdUri;
    }

    /**
     * {@return the value that refines the scheme, empty for none}
     */
    public String value() {
        return value;
    }

    /**
     * {@return the ticks per second of the presentation time and duration}
     */
    public long timescale() {
        return timescale;
    }

    /**
     * {@return the presentation time of the event on the media timeline, in ticks of the timescale}
     */
    public long presentationTime() {
        return presentationTime;
    }

    /**
     * {@return the presentation time of the event, in microseconds, rounded to nearest}
     */
    public long presentationMicros() {
        return Rational.timeBaseOf(timescale).toMicros(presentationTime);
    }

    /**
     * {@return the duration of the event in ticks of the timescale, or {@link #UNKNOWN_DURATION}}
     */
    public long duration() {
        return duration;
    }

    /**
     * {@return the identifier of the event}
     */
    public long id() {
        return id;
    }

    /**
     * {@return the message, a copy; empty when the event carries none}
     */
    public byte[] messageData() {
        return messageData.clone();
    }

    /**
     * Returns the whole {@code emsg} box of the event, with its 32-bit size and type: a version 1 box, which states
     * the presentation time itself, as CMAF writes event messages.
     *
     * @return the box
     * @throws IllegalStateException if the box would exceed {@code 2^32 - 1} bytes
     */
    public byte[] toBox() {
        var scheme = schemeIdUri.getBytes(StandardCharsets.UTF_8);
        var text = value.getBytes(StandardCharsets.UTF_8);
        var size = 12L + 20 + scheme.length + 1 + text.length + 1 + messageData.length;
        if (size > Integer.MAX_VALUE - 8) {
            throw new IllegalStateException("an emsg box of " + size + " bytes");
        }
        var box = new ByteArrayOutputStream((int) size);
        var header = ByteBuffer.allocate(32);
        header.putInt((int) size);
        header.putInt(EMSG);
        header.putInt(1 << 24);
        header.putInt((int) timescale);
        header.putLong(presentationTime);
        header.putInt((int) duration);
        header.putInt((int) id);
        box.writeBytes(header.array());
        box.writeBytes(scheme);
        box.write(0);
        box.writeBytes(text);
        box.write(0);
        box.writeBytes(messageData);
        return box.toByteArray();
    }

    private static int readInt(byte[] bytes, int at) {
        return (bytes[at] & 0xFF) << 24 | (bytes[at + 1] & 0xFF) << 16 | (bytes[at + 2] & 0xFF) << 8
                | bytes[at + 3] & 0xFF;
    }

    @Override
    public boolean equals(Object other) {
        return other instanceof EventMessage that && timescale == that.timescale
                && presentationTime == that.presentationTime && duration == that.duration && id == that.id
                && schemeIdUri.equals(that.schemeIdUri) && value.equals(that.value)
                && Arrays.equals(messageData, that.messageData);
    }

    @Override
    public int hashCode() {
        return Objects.hash(schemeIdUri, value, timescale, presentationTime, duration, id,
                Arrays.hashCode(messageData));
    }

    @Override
    public String toString() {
        return "EventMessage[schemeIdUri=" + schemeIdUri + ", value=" + value + ", timescale=" + timescale
                + ", presentationTime=" + presentationTime + ", duration=" + duration + ", id=" + id
                + ", messageData=" + messageData.length + " bytes]";
    }
}
