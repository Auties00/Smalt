package com.github.auties00.smalt.transcode;

import com.github.auties00.smalt.container.Containers;
import com.github.auties00.smalt.container.Demuxer;
import com.github.auties00.smalt.io.MediaSource;
import com.github.auties00.smalt.testkit.io.InterruptedFiles;
import com.github.auties00.smalt.testkit.io.InterruptedReaders;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Interrupts the demuxers that join the inputs of a transcode at every wait, the ones of their listener included.
 */
@DisplayName("the demuxers that join the inputs of a transcode")
class SegmentedDemuxerInterruptTest {
    private static Demuxer open(InterruptedFiles interrupts, String sample) throws Exception {
        var path = "/com/github/auties00/smalt/fuzz/DemuxerFuzzTestInputs/" + sample;
        try (var input = SegmentedDemuxerInterruptTest.class.getResourceAsStream(path)) {
            return Containers.openDemuxer(interrupts.of(MediaSource.of(input.readAllBytes())));
        }
    }

    private static MergedDemuxer joined(InterruptedFiles interrupts, List<String> starts) throws Exception {
        var video = new ConcatDemuxer(List.of(open(interrupts, "mp4/valid-h264-aac.mp4"),
                open(interrupts, "mp4/valid-h264-aac.mp4"), open(interrupts, "mp4/valid-h264-aac.mp4")));
        var merged = new MergedDemuxer(List.of(video, open(interrupts, "matroska/valid-vp9-opus-srt.mkv")));
        merged.segmentListener((trackId, track, startMicros) -> {
            interrupts.point();
            starts.add(trackId + " " + track.codec() + " " + startMicros);
        });
        return merged;
    }

    @Test
    @DisplayName("go on after an interrupt of any read as if there had been none")
    void joinedFiles() throws Exception {
        var interrupts = new InterruptedFiles();
        var plainStarts = new ArrayList<String>();
        var starts = new ArrayList<String>();
        try (var plain = joined(new InterruptedFiles(), plainStarts); var demuxer = joined(interrupts, starts)) {
            assertEquals(plain.tracks(), demuxer.tracks());
            InterruptedReaders.assertRetries(plain, demuxer, interrupts, 0);
            assertEquals(4, plainStarts.size());
            assertEquals(plainStarts, starts, "each file starts once");
        }
    }

    @Test
    @DisplayName("seek every input or none")
    void mergedSeeks() throws Exception {
        var interrupts = new InterruptedFiles();
        var none = new InterruptedFiles();
        try (var plain = new MergedDemuxer(List.of(open(none, "mp4/valid-h264-aac.mp4"),
                     open(none, "matroska/valid-vp9-opus-srt.mkv"), open(none, "matroska/valid-h264-ac3.mkv"),
                     open(none, "mpegTs/valid-h264-aac.ts")));
             var demuxer = new MergedDemuxer(List.of(open(interrupts, "mp4/valid-h264-aac.mp4"),
                     open(interrupts, "matroska/valid-vp9-opus-srt.mkv"),
                     open(interrupts, "matroska/valid-h264-ac3.mkv"),
                     open(interrupts, "mpegTs/valid-h264-aac.ts")))) {
            InterruptedReaders.assertRetries(plain, demuxer, interrupts, 12);
        }
    }
}
