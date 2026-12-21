package com.github.auties00.smalt.container.internal;

import com.github.auties00.smalt.container.Demuxer;
import com.github.auties00.smalt.track.Packet;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Predicate;

/**
 * Walks the packets of a track as a demuxer returns them, without their bytes, for the demuxers that hold the timing
 * of every packet in memory, such as an MP4 file's sample table, so that the timestamps of a whole track are checked
 * against its samples without reading the media data.
 *
 * <p>A demuxer registers its walk from the static initializer of its class, which has run once an instance exists.
 */
public final class TrackTimings {
    /**
     * Walks the packets of one track of one kind of demuxer.
     */
    @FunctionalInterface
    public interface Walk {
        /**
         * Hands the packets of a track, from its first, to a visitor until the visitor declines one or the track
         * ends; each packet carries what a read would return but its bytes, which are empty.
         *
         * @param demuxer the demuxer, of the kind the walk was registered for
         * @param trackId the identifier of the track
         * @param visitor takes each packet and tells whether to go on
         * @return {@code true} when the walk handed the packets, {@code false} when the demuxer does not hold their
         * timing in memory (a fragmented file not indexed yet) or a packet would carry what the walk does not tell (a
         * change of sample description)
         */
        boolean walk(Demuxer demuxer, int trackId, Predicate<Packet> visitor);
    }

    /**
     * The walks, by the class of the demuxer.
     */
    private static final Map<Class<?>, Walk> WALKS = new ConcurrentHashMap<>();

    /**
     * Prevents instantiation.
     */
    private TrackTimings() {
        throw new AssertionError();
    }

    /**
     * Registers the walk of one kind of demuxer.
     *
     * @param type the demuxer class
     * @param walk how the demuxer hands the packets of a track
     */
    public static void register(Class<?> type, Walk walk) {
        WALKS.put(type, walk);
    }

    /**
     * Walks the packets of a track without their bytes, when the demuxer holds their timing in memory.
     *
     * @param demuxer the demuxer reading the track
     * @param trackId the identifier of the track
     * @param visitor takes each packet and tells whether to go on
     * @return {@code true} when the packets were walked, {@code false} when the demuxer cannot
     */
    public static boolean walk(Demuxer demuxer, int trackId, Predicate<Packet> visitor) {
        var walk = WALKS.get(demuxer.getClass());
        return walk != null && walk.walk(demuxer, trackId, visitor);
    }
}
