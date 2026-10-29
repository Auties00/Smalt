package com.github.auties00.smalt.subtitle;

import com.github.auties00.smalt.track.Codec;
import com.github.auties00.smalt.track.Track;

import java.util.Locale;
import java.util.Objects;

/**
 * Names the text stream a caption decoder reads out of a caption track: a CEA-608 caption or text channel or a CEA-708
 * caption service.
 *
 * <p>A CEA-608 channel ({@link #cea608(int)}) is one of the four caption channels CC1 to CC4 of line 21: CC1 and CC2
 * in field 1, CC3 and CC4 in field 2; CC1 carries the primary captions. A CEA-608 text channel
 * ({@link #cea608Text(int)}) is one of the four text channels T1 to T4, which share the data channels of CC1 to CC4
 * (T1 and T2 in field 1, T3 and T4 in field 2) and carry text that is not tied to the program, shown in a box of
 * text that rolls up. A CEA-708 service ({@link #cea708(int)}) is
 * one of the 63 caption services of the digital caption channel; service 1 carries the primary captions.
 *
 * <p>Instances are immutable and thread-safe.
 *
 * @param kind the kind of stream
 * @param number the caption or text channel (1 to 4) or the service (1 to 63)
 */
public record CaptionService(Kind kind, int number) {
    /**
     * Enumerates the kinds of caption streams.
     */
    public enum Kind {
        /**
         * A CEA-608 caption channel, read from {@link Codec#CEA_608} and {@link Codec#CEA_708} tracks.
         */
        CEA_608,

        /**
         * A CEA-608 text channel, read from {@link Codec#CEA_608} and {@link Codec#CEA_708} tracks.
         */
        CEA_608_TEXT,

        /**
         * A CEA-708 caption service, read from {@link Codec#CEA_708} tracks.
         */
        CEA_708
    }

    /**
     * Validates the service.
     *
     * @throws IllegalArgumentException if {@code number} is out of the range of its kind
     */
    public CaptionService {
        Objects.requireNonNull(kind, "kind");
        var valid = switch (kind) {
            case CEA_608, CEA_608_TEXT -> number >= 1 && number <= 4;
            case CEA_708 -> number >= 1 && number <= 63;
        };
        if (!valid) {
            throw new IllegalArgumentException("invalid " + kind.name().toLowerCase(Locale.ROOT) + " number " + number);
        }
    }

    /**
     * Returns a CEA-608 caption channel.
     *
     * @param channel the channel, 1 to 4 for CC1 to CC4
     * @return the service
     * @throws IllegalArgumentException if {@code channel} is not from 1 to 4
     */
    public static CaptionService cea608(int channel) {
        return new CaptionService(Kind.CEA_608, channel);
    }

    /**
     * Returns a CEA-608 text channel.
     *
     * @param channel the channel, 1 to 4 for T1 to T4
     * @return the service
     * @throws IllegalArgumentException if {@code channel} is not from 1 to 4
     */
    public static CaptionService cea608Text(int channel) {
        return new CaptionService(Kind.CEA_608_TEXT, channel);
    }

    /**
     * Returns a CEA-708 caption service.
     *
     * @param service the service number, 1 to 63
     * @return the service
     * @throws IllegalArgumentException if {@code service} is not from 1 to 63
     */
    public static CaptionService cea708(int service) {
        return new CaptionService(Kind.CEA_708, service);
    }

    /**
     * Returns the service decoded from a track when the caller names none.
     *
     * <p>That is CC1 for {@link Codec#CEA_608} and {@link Codec#CEA_708} tracks, which carries the primary captions
     * and is present in every ATSC caption stream.
     *
     * @param track the caption track
     * @return the service
     * @throws IllegalArgumentException if the track's codec is not a caption codec
     */
    public static CaptionService defaultFor(Track track) {
        Objects.requireNonNull(track, "track");
        return switch (track.codec()) {
            case CEA_608, CEA_708 -> cea608(1);
            default -> throw new IllegalArgumentException(track.codec().displayName() + " is not a caption codec");
        };
    }

    /**
     * Returns whether a track of a codec can carry this service.
     *
     * @param codec the codec of the track
     * @return {@code true} when the service can be read from the codec's packets
     */
    public boolean readableFrom(Codec codec) {
        return switch (kind) {
            case CEA_608, CEA_608_TEXT -> codec == Codec.CEA_608 || codec == Codec.CEA_708;
            case CEA_708 -> codec == Codec.CEA_708;
        };
    }

    @Override
    public String toString() {
        return switch (kind) {
            case CEA_608 -> "CC" + number;
            case CEA_608_TEXT -> "T" + number;
            case CEA_708 -> "service " + number;
        };
    }
}
