package com.github.auties00.smalt.audio.ac3;

/**
 * Enumerates the coordinate systems an E-AC-3 audio object's position refers to (ETSI TS 103 420 clause 4.2).
 */
public enum Ac3ObjectAnchor {
    /**
     * Room-anchored: x from 0 at the left wall to 1 at the right wall, y from 0 at the front wall to 1 at the back
     * wall, z from -1 at the floor to 1 at the ceiling.
     */
    ROOM,

    /**
     * Screen-anchored: x from 0 at the left screen edge to 1 at the right one, y as in the room, z from -1 at the
     * bottom screen edge to 1 at the top one.
     */
    SCREEN,

    /**
     * Speaker-anchored: the object plays from one loudspeaker of a bed, named by its speaker.
     */
    SPEAKER
}
