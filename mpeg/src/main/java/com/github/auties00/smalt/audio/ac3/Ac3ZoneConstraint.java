package com.github.auties00.smalt.audio.ac3;

/**
 * Enumerates the horizontal zone constraints of an E-AC-3 audio object (ETSI TS 103 420 table 20): the loudspeaker
 * zones of the room the object may not be rendered to.
 */
public enum Ac3ZoneConstraint {
    /**
     * Every zone may be used.
     */
    NONE,

    /**
     * The back zone is excluded.
     */
    NO_BACK,

    /**
     * The side zone is excluded.
     */
    NO_SIDES,

    /**
     * Only the centre-and-back zone may be used.
     */
    CENTER_AND_BACK_ONLY,

    /**
     * Only the screen zone may be used.
     */
    SCREEN_ONLY,

    /**
     * Only the surround zone may be used.
     */
    SURROUND_ONLY
}
