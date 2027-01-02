package com.github.auties00.smalt.transcode;

/**
 * Signals a stage whose stream shows nothing in the kept range; the job turns it into an
 * {@link IllegalArgumentException} that tells where the media lies.
 */
final class EmptyRangeException extends IllegalArgumentException {
    /**
     * The identifier of the input track that shows nothing.
     */
    private final int trackId;

    EmptyRangeException(String message, int trackId) {
        super(message);
        this.trackId = trackId;
    }

    /**
     * {@return the identifier of the input track that shows nothing}
     */
    int trackId() {
        return trackId;
    }
}
