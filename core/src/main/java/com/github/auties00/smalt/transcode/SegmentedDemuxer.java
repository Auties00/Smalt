package com.github.auties00.smalt.transcode;

import com.github.auties00.smalt.container.Demuxer;
import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.track.Track;
import java.io.IOException;

/**
 * A demuxer whose tracks continue with the tracks of later files, as a concatenation's do.
 */
interface SegmentedDemuxer extends Demuxer {
    /**
     * Receives the start of a later file, per track.
     */
    @FunctionalInterface
    interface Listener {
        /**
         * Receives the start of a later file in a track, before the file's first packet of the track is read.
         *
         * @param trackId the identifier of the track, as {@link #tracks()} numbers it
         * @param track the file's track, with that identifier and the time base of the track
         * @param startMicros the start of the file on the demuxer's timeline, in microseconds
         * @throws IOException if reading the source fails
         * @throws MediaException if the data is corrupt, unsupported or exceeds the limits
         * @throws InterruptedException if the thread is interrupted while it waits for the source
         */
        void segmentStarted(int trackId, Track track, long startMicros)
                throws IOException, MediaException, InterruptedException;
    }

    /**
     * Sets the receiver of the starts of later files.
     *
     * @param listener the receiver, or {@code null} for none
     */
    void segmentListener(Listener listener);
}
