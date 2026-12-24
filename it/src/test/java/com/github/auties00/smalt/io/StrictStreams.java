package com.github.auties00.smalt.io;

import java.io.ByteArrayInputStream;

/** Makes sources over a stream read once that hold a parser to what it released. */
public final class StrictStreams {
    private StrictStreams() {
        throw new AssertionError();
    }

    /**
     * Returns a source over bytes read once, front to back, that fails every read of a byte the parser gave back, also
     * while the byte is still in memory: a small file then behaves as a large one.
     *
     * @param data the bytes
     * @param sized whether the source knows its length
     * @return the source
     */
    public static MediaSource of(byte[] data, boolean sized) {
        return new StreamMediaSource(new ByteArrayInputStream(data), null, sized ? data.length : -1,
                StreamSourceOptions.defaults(), true);
    }
}
