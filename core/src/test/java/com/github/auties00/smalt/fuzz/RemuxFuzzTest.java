package com.github.auties00.smalt.fuzz;

import com.code_intelligence.jazzer.junit.FuzzTest;
import com.github.auties00.smalt.container.Containers;
import com.github.auties00.smalt.container.DemuxerOptions;
import com.github.auties00.smalt.container.mp4.Mp4Remuxer;
import com.github.auties00.smalt.container.mp4.RemuxOptions;
import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.io.MediaSink;
import com.github.auties00.smalt.io.MediaSource;
import com.github.auties00.smalt.metadata.MediaTags;
import com.github.auties00.smalt.metadata.TagEditor;
import com.github.auties00.smalt.metadata.TagReadOptions;
import com.github.auties00.smalt.testkit.Throwing;
import com.github.auties00.smalt.testkit.fuzz.Fuzz;
import com.github.auties00.smalt.testkit.fuzz.FuzzRemux;

/**
 * Fuzz target of the MP4 remuxer ({@link Mp4Remuxer}), which reads any container Smalt demuxes and writes its
 * tracks to a fast-start MP4 file. A remuxed file must be read back by Smalt's demuxer with the tracks and the
 * packet count the remuxer reports and with the bytes, key frames and distances of the input's packets; with the input's tags
 * carried over, its tags must read back and its chapters add their chapter track and its timecode its timecode track.
 */
class RemuxFuzzTest {
    @FuzzTest
    void mp4(byte[] data) throws Exception {
        var run = Fuzz.start("remux");
        var options = RemuxOptions.builder()
                .limits(Fuzz.FILE_LIMITS)
                .allAudioTracks()
                .allSubtitleTracks()
                .noTags()
                .build();
        var sink = MediaSink.memory();
        Throwing.ifPresent(run.value("remux", () -> Mp4Remuxer.remux(MediaSource.of(data), sink, options)), result -> {
            var output = sink.toByteArray();
            if (output.length != result.outputSize()) {
                throw new AssertionError("wrote " + output.length + " bytes, reported " + result.outputSize());
            }
            FuzzRemux.check(data, output, result, false);
            run.output();
        });
    }

    @FuzzTest
    void tags(byte[] data) throws Exception {
        var run = Fuzz.start("remux tags");
        var options = RemuxOptions.builder()
                .limits(Fuzz.FILE_LIMITS)
                .allAudioTracks()
                .build();
        var sink = MediaSink.memory();
        Throwing.ifPresent(run.value("remux", () -> Mp4Remuxer.remux(MediaSource.of(data), sink, options)), result -> {
            var output = sink.toByteArray();
            MediaTags tags;
            try {
                tags = TagEditor.read(MediaSource.of(output), TagReadOptions.builder()
                        .limits(Fuzz.FILE_LIMITS).build());
            } catch (MediaException exception) {
                throw new AssertionError("the tags of the remuxed file do not read back", exception);
            }
            // the result reports the copied tracks; the chapters add a chapter track and a timecode a timecode track
            var expected = result.tracks().size() + (tags.chapters().isEmpty() ? 0 : 1)
                    + (tags.get("timecode").isEmpty() ? 0 : 1);
            try (var demuxer = Containers.openDemuxer(MediaSource.of(output), DemuxerOptions.builder()
                    .limits(Fuzz.FILE_LIMITS.toBuilder().maxFrames(Integer.MAX_VALUE).build())
                    .build())) {
                if (demuxer.tracks().size() != expected) {
                    throw new AssertionError("the remuxed file holds " + demuxer.tracks() + ", reported "
                            + result.tracks() + " and " + tags.chapters().size() + " chapters");
                }
            } catch (MediaException exception) {
                throw new AssertionError("the remuxed file does not demux", exception);
            }
            run.output();
        });
    }
}
