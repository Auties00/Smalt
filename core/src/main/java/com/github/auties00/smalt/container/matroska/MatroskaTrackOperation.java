package com.github.auties00.smalt.container.matroska;

import java.util.Arrays;
import java.util.List;
import java.util.Objects;

/**
 * Describes the {@code TrackOperation} of a Matroska virtual track (RFC 9559 sections 5.1.4.1.30 and 18.8): a track
 * with no blocks of its own, made by combining other tracks. Instances are immutable and thread-safe.
 *
 * <p>Its {@code TrackCombinePlanes} lists the video tracks that are the planes of a 3D picture, each with its
 * {@linkplain PlaneType role}; its {@code TrackJoinBlocks} lists the tracks whose blocks, taken together, are the
 * blocks of the virtual track. Tracks are named by their identifiers in the demuxer or muxer, the track numbers of
 * the file; {@link MatroskaDemuxer#trackOperation(int)} reads it and
 * {@link MatroskaMuxer#addVirtualTrack(com.github.auties00.smalt.track.Track, java.util.Set, MatroskaTrackOperation)}
 * writes it.
 *
 * @param planes the planes of {@code TrackCombinePlanes}, in file order; empty when the operation combines none
 * @param joinedTracks the tracks of {@code TrackJoinBlocks}, in file order; empty when the operation joins none
 */
public record MatroskaTrackOperation(List<Plane> planes, List<Integer> joinedTracks) {
    /**
     * Enumerates the {@code TrackPlaneType} values of RFC 9559 (table 20).
     */
    public enum PlaneType {
        /**
         * The left eye ({@code TrackPlaneType} 0).
         */
        LEFT_EYE,

        /**
         * The right eye ({@code TrackPlaneType} 1).
         */
        RIGHT_EYE,

        /**
         * The background ({@code TrackPlaneType} 2).
         */
        BACKGROUND;

        /**
         * {@return the {@code TrackPlaneType} value}
         */
        public int code() {
            return ordinal();
        }

        /**
         * Returns the plane type of a {@code TrackPlaneType} value.
         *
         * @param code the value
         * @return the type, or {@code null} for a value RFC 9559 does not define
         */
        static PlaneType of(long code) {
            return code >= 0 && code < values().length ? values()[(int) code] : null;
        }
    }

    /**
     * Describes one {@code TrackPlane} of a {@code TrackCombinePlanes}.
     *
     * @param trackId the track holding the plane
     * @param type the role of the plane
     */
    public record Plane(int trackId, PlaneType type) {
        /**
         * Constructs a plane.
         *
         * @param trackId the track holding the plane
         * @param type the role of the plane
         */
        public Plane {
            Objects.requireNonNull(type, "type");
        }
    }

    /**
     * Constructs an operation.
     *
     * @param planes the planes, copied
     * @param joinedTracks the joined tracks, copied
     * @throws IllegalArgumentException if the operation neither combines planes nor joins tracks
     */
    public MatroskaTrackOperation {
        planes = List.copyOf(planes);
        joinedTracks = List.copyOf(joinedTracks);
        if (planes.isEmpty() && joinedTracks.isEmpty()) {
            throw new IllegalArgumentException("a track operation combines planes or joins tracks");
        }
    }

    /**
     * Returns the operation that combines planes into a 3D track.
     *
     * @param planes the planes, at least one
     * @return the operation
     * @throws IllegalArgumentException if {@code planes} is empty
     */
    public static MatroskaTrackOperation combinePlanes(Plane... planes) {
        return new MatroskaTrackOperation(List.of(planes), List.of());
    }

    /**
     * Returns the operation that joins the blocks of tracks into one track.
     *
     * @param trackIds the tracks, at least one
     * @return the operation
     * @throws IllegalArgumentException if {@code trackIds} is empty
     */
    public static MatroskaTrackOperation joinBlocks(int... trackIds) {
        return new MatroskaTrackOperation(List.of(), Arrays.stream(trackIds).boxed().toList());
    }
}
