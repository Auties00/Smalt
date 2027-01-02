package com.github.auties00.smalt.container.internal;

import com.github.auties00.smalt.track.AudioTrack;
import com.github.auties00.smalt.track.Packet;
import com.github.auties00.smalt.track.Rational;
import com.github.auties00.smalt.track.Track;

/**
 * Turns the end a track declares into the length it plays, for muxers of containers that count samples from the first
 * one and store no start.
 */
public final class PlayedLength {
    private PlayedLength() {
    }

    /**
     * {@return the time a track starts by its first packet, in its time base: zero for one that starts before zero or
     * has
     * no timestamp}
     *
     * @param first the first packet
     */
    public static long start(Packet first) {
        var time = first.pts() != Packet.NO_TIMESTAMP ? first.pts() : first.dts();
        return time == Packet.NO_TIMESTAMP ? 0 : Math.max(0, time);
    }

    /**
     * {@return where a track ends, in its time base, or -1 when nothing ends it: a duration that is only
     * {@linkplain Track#durationStated() stated} leaves nothing out}
     *
     * @param track the track that declares it
     */
    public static long end(Track track) {
        return track.durationStated() ? -1 : track.duration();
    }

    /**
     * {@return the time between the start of a track and the end it declares, non-negative}
     *
     * @param track a track of known duration
     * @param start the start, as {@link #start(Packet)} returns it
     * @param target the time base of the result
     */
    public static long of(Track track, long start, Rational target) {
        return track.timeBase().rescale(Math.max(0, track.duration() - start), target);
    }

    /**
     * {@return how far the end a track declares, or that of its last packet, may lie before the end of what its packets
     * hold for the rounding of its times alone, in its time base: two milliseconds when its duration is only
     * {@linkplain Track#durationStated() stated}, two units of a {@linkplain AudioTrack#timestampPrecision() precision}
     * coarser than the time base, otherwise 0}
     *
     * @param track the track that declares it
     */
    public static long rounding(Track track) {
        if (!(track instanceof AudioTrack audio)) {
            return 0;
        }
        var units = audio.timestampPrecision().equals(audio.timeBase()) ? 0
                : audio.timestampPrecision().rescale(2, audio.timeBase());
        return track.durationStated() ? Math.max(units, new Rational(1, 1000).rescale(2, audio.timeBase())) : units;
    }
}
