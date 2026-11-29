package com.github.auties00.smalt.audio.ac3;

import com.github.auties00.smalt.audio.Speaker;

import java.util.Objects;
import java.util.Optional;
import java.util.OptionalDouble;

/**
 * Describes the properties of one E-AC-3 audio object after one metadata update (ETSI TS 103 420 clauses 4.4 and
 * 5.2): the {@code metadata_update} the decoder interface provides.
 *
 * <p>An update takes effect at {@link #sampleOffset()} and its values are reached {@link #rampDuration()} samples
 * later, gliding from the values of the update before. Instances are immutable and thread-safe.
 *
 * @param object the index of the object, its channel in the {@link Ac3ObjectAudio#OBJECTS} output
 * @param sampleOffset the first sample the update applies to, counted from the first sample of the access unit
 * whose metadata carried it; it may lie past the end of the access unit
 * @param rampDuration the number of samples over which the properties glide to the update's values
 * @param active whether the object's essence is not silent
 * @param anchor the coordinate system of the position
 * @param speaker the loudspeaker a {@link Ac3ObjectAnchor#SPEAKER speaker-anchored} object plays from, empty for
 * the other anchors
 * @param x the x coordinate of a room- or screen-anchored object, from 0 to 1, or 0.5 for a speaker-anchored one
 * @param y the y coordinate, from 0 to 1, or 0.5 for a speaker-anchored object
 * @param z the z coordinate, from -1 to 1, or 0 for a speaker-anchored object
 * @param distanceFactor the distance factor of an object outside the room (clause 5.2.1.2), positive infinity for
 * an object at infinity, or empty for an object inside the room
 * @param width the width, from 0 to 1 in units of the room width
 * @param depth the depth, from 0 to 1
 * @param height the height, from 0 to 1
 * @param gain the gain in dB, from negative infinity (muted) to 15
 * @param priority the priority, from 0 to 1
 * @param channelLock whether the object is rendered by the single loudspeaker closest to it
 * @param zoneConstraint the horizontal zones the object may not be rendered to
 * @param elevation whether the object may be rendered by loudspeakers above or below the listener
 * @param screenFactor the screen factor of a screen-anchored object, from 0.125 to 1, or 0
 * @param depthFactor the depth factor of a screen-anchored object, from 0.25 to 2
 * @param divergence the divergence, from 0 to 1, with which the object's energy spreads along the x axis
 */
public record Ac3ObjectUpdate(int object, int sampleOffset, int rampDuration, boolean active, Ac3ObjectAnchor anchor,
                              Optional<Speaker> speaker, double x, double y, double z, OptionalDouble distanceFactor,
                              double width, double depth, double height, double gain, double priority,
                              boolean channelLock, Ac3ZoneConstraint zoneConstraint, boolean elevation,
                              double screenFactor, double depthFactor, double divergence) {
    /**
     * Validates the references.
     *
     * @throws NullPointerException if a reference component is {@code null}
     */
    public Ac3ObjectUpdate {
        Objects.requireNonNull(anchor, "anchor");
        Objects.requireNonNull(speaker, "speaker");
        Objects.requireNonNull(distanceFactor, "distanceFactor");
        Objects.requireNonNull(zoneConstraint, "zoneConstraint");
    }
}
