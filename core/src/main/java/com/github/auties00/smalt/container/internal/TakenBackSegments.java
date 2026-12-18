package com.github.auties00.smalt.container.internal;

/**
 * A segment sink of the module that needs to know when a muxer took back a call that opened segments: a segment it
 * opened then and did not complete is not owed by the muxer, which may write something else next, while one that an
 * interrupt left behind in a call that returned is written again before anything else. No public API offers this.
 */
public interface TakenBackSegments {
    /**
     * Receives the news that the muxer took back its last call: the segments it opened in it and did not complete
     * are not owed.
     */
    void takenBack();
}
