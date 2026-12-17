package com.github.auties00.smalt.container.mp4;

import java.util.List;

/**
 * The lengths of the tables that the movie fragments of a file extend, taken after a fragment was indexed, so that the
 * fragments indexed later can be taken out again. The tables themselves only grow.
 */
final class FragmentTables {
    private final List<Mp4Track> tracks;

    private final int[] samples;

    private final long[] nextNumbers;

    private final long[] nextTimes;

    private final CencSamples.Length[] encryption;

    private final int compressedBoxes;

    private FragmentTables(List<Mp4Track> tracks, int compressedBoxes) {
        this.tracks = tracks;
        this.samples = new int[tracks.size()];
        this.nextNumbers = new long[samples.length];
        this.nextTimes = new long[samples.length];
        this.encryption = new CencSamples.Length[samples.length];
        this.compressedBoxes = compressedBoxes;
        for (var index = 0; index < samples.length; index++) {
            var track = tracks.get(index);
            samples[index] = track.samples.count;
            nextNumbers[index] = track.samples.nextNumber;
            nextTimes[index] = track.nextFragmentDts;
            encryption[index] = track.cenc != null ? track.cenc.length() : null;
        }
    }

    /**
     * Takes the present lengths of the tables.
     *
     * @param tracks every track of the movie
     * @param compression the map of the compressed boxes, or {@code null} for none
     * @return the lengths
     */
    static FragmentTables of(List<Mp4Track> tracks, CompressedBoxes compression) {
        return new FragmentTables(tracks, compression != null ? compression.count() : 0);
    }

    /**
     * Cuts the tables of the tracks back to these lengths.
     */
    void restore() {
        for (var index = 0; index < samples.length; index++) {
            var track = tracks.get(index);
            track.samples.truncate(samples[index], nextNumbers[index]);
            track.nextFragmentDts = nextTimes[index];
            if (encryption[index] != null) {
                track.cenc.truncate(encryption[index]);
            }
        }
    }

    /**
     * {@return the number of compressed boxes of the map}
     */
    int compressedBoxes() {
        return compressedBoxes;
    }
}
