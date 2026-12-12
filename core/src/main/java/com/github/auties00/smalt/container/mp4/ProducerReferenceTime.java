package com.github.auties00.smalt.container.mp4;

import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.internal.heif.BoxCursor;

import java.time.Instant;

/**
 * Associates a media time of a track with a wall-clock time, as a producer reference time box ({@code prft},
 * ISO/IEC 14496-12 clause 8.16.5) before a movie fragment declares it, so that a live player can measure its
 * latency to the producer. {@link Mp4Demuxer#producerReferenceTimes()} reads them, and a
 * {@link FragmentedMp4Muxer} whose options set
 * {@link FragmentedMp4MuxerOptions#producerReferenceClock() a producer reference clock} writes one before each
 * movie fragment.
 *
 * <p>Instances are immutable and thread-safe.
 *
 * @param trackId the identifier of the reference track, as the file numbers it
 * @param ntpTimestamp the wall-clock time in the 64-bit NTP format: seconds since 1900-01-01T00:00:00Z in the high
 * 32 bits, the fraction of a second in the low 32 bits
 * @param mediaTime the media time of the reference track, in its media timescale, the wall-clock time corresponds
 * to; an unsigned value ({@link Long#compareUnsigned} orders it)
 * @param flags the flags of the box, which tell which event the wall-clock time is the time of (ISO/IEC 14496-12
 * clause 8.16.5.3), such as {@link #WRITTEN} for the time the fragment was written
 */
public record ProducerReferenceTime(long trackId, long ntpTimestamp, long mediaTime, int flags) {
    /**
     * The flags of a box whose wall-clock time is the time the movie fragment that follows it was written to the
     * file.
     */
    public static final int WRITTEN = 4;

    /**
     * The seconds from the NTP epoch, 1900-01-01T00:00:00Z, to the Unix epoch.
     */
    private static final long NTP_TO_UNIX = 2_208_988_800L;

    /**
     * Validates the fields.
     *
     * @throws IllegalArgumentException if the track identifier does not fit an unsigned 32-bit field or the flags
     * do not fit 24 bits
     */
    public ProducerReferenceTime {
        if (trackId < 0 || trackId > 0xFFFFFFFFL || (flags & ~0xFFFFFF) != 0) {
            throw new IllegalArgumentException("invalid producer reference time");
        }
    }

    /**
     * Returns the wall-clock time of {@link #ntpTimestamp()}, to the nanosecond.
     *
     * @return the time, in the NTP era that starts in 1900
     */
    public Instant time() {
        var seconds = ntpTimestamp >>> 32;
        var nanos = ((ntpTimestamp & 0xFFFFFFFFL) * 1_000_000_000L) >>> 32;
        return Instant.ofEpochSecond(seconds - NTP_TO_UNIX, nanos);
    }

    /**
     * Converts a wall-clock time to the 64-bit NTP format.
     *
     * @param time the time, within the NTP era that starts in 1900
     * @return the NTP timestamp
     * @throws IllegalArgumentException if the time is outside that era
     */
    public static long ntpTimestamp(Instant time) {
        var seconds = time.getEpochSecond() + NTP_TO_UNIX;
        if (seconds < 0 || seconds > 0xFFFFFFFFL) {
            throw new IllegalArgumentException(time + " is outside the NTP era");
        }
        return seconds << 32 | ((long) time.getNano() << 32) / 1_000_000_000L;
    }

    /**
     * Parses the payload of a {@code prft} box.
     *
     * @param body the payload
     * @return the reference time, or {@code null} for a truncated box
     */
    static ProducerReferenceTime parse(BoxCursor body) throws MediaException.Malformed {
        if (body.remaining() < 20) {
            return null;
        }
        var header = body.fullBoxHeader();
        var version = header >>> 24;
        var trackId = body.u32();
        var ntp = body.u64();
        if (version == 1 && body.remaining() < 8) {
            return null;
        }
        var media = version == 1 ? body.u64() : body.u32();
        return new ProducerReferenceTime(trackId, ntp, media, header & 0xFFFFFF);
    }

    /**
     * Writes this reference time as a version 1 {@code prft} box.
     *
     * @param writer the box writer
     */
    void write(BoxWriter writer) {
        writer.beginFull(BoxTypes.PRFT, 1, flags);
        writer.u32(trackId);
        writer.u64(ntpTimestamp);
        writer.u64(mediaTime);
        writer.end();
    }
}
