package com.github.auties00.smalt.container.internal;

import com.github.auties00.smalt.container.Demuxer;
import com.github.auties00.smalt.container.mp4.Mp4Demuxer;

import com.github.auties00.smalt.exception.MediaException;
import java.io.IOException;

/**
 * Gives the totals of a track that a demuxer knows from its index without reading the packets,
 * for the probe API.
 *
 * @param sampleCount the number of samples of a track, by track identifier, or {@code -1} when unknown
 * @param sampleBytes the total size in bytes of the samples of a track, by track identifier, or {@code -1}
 *                    when unknown
 * @param startMicros the time a track starts in microseconds, by track identifier, or {@code -1} when unknown
 */
public record TrackStatistics(Total sampleCount, Total sampleBytes, Total startMicros) {
    /**
     * Gives a total of a track, which the demuxer may read from its source.
     */
    @FunctionalInterface
    public interface Total {
        /**
         * Returns the total of a track.
         *
         * @param trackId the track identifier
         * @return the total, or {@code -1} when unknown
         * @throws IOException if reading the source fails
         * @throws MediaException if the data is corrupt, unsupported or exceeds the limits
         * @throws InterruptedException if the thread is interrupted while it waits for the source
         */
        long applyAsLong(int trackId) throws IOException, MediaException, InterruptedException;
    }

    /**
     * Returns the statistics a demuxer can give from its index.
     *
     * @param demuxer the open demuxer whose index is read
     * @return the statistics, or {@code null} when the demuxer keeps no index of sample sizes
     */
    public static TrackStatistics of(Demuxer demuxer) {
        return switch (demuxer) {
            case Mp4Demuxer mp4 -> new TrackStatistics(mp4::sampleCount, mp4::sampleBytes, mp4::trackStartMicros);
            default -> null;
        };
    }
}
