package com.github.auties00.smalt.aot.internal;

import com.github.auties00.smalt.container.Containers;
import com.github.auties00.smalt.io.MediaSink;
import com.github.auties00.smalt.io.MediaSource;
import com.github.auties00.smalt.track.Codec;
import com.github.auties00.smalt.track.Packet;
import com.github.auties00.smalt.track.Track;
import com.github.auties00.smalt.track.VideoTrack;
import com.github.auties00.smalt.transcode.AudioTranscodeOptions;
import com.github.auties00.smalt.transcode.OutputContainer;
import com.github.auties00.smalt.transcode.TranscodeOptions;
import com.github.auties00.smalt.transcode.Transcoder;
import java.io.IOException;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

/**
 * Checks the files of the joined inputs training workload: the merged and concatenated transcodes produce the tracks
 * and durations their inputs imply.
 */
@DisplayName("joined inputs training files")
class JoinedInputsTest {
    @Nested
    @TestInstance(TestInstance.Lifecycle.PER_CLASS)
    @DisplayName("the joined inputs")
    class Joined {
        private byte[] mp4;
        private List<ContainerWorkloads.JoinedJob> jobs;

        @BeforeAll
        void write() throws Exception {
            mp4 = SyntheticFiles.mp4(320, 180, 2);
            var m4a = SyntheticFiles.m4a(2);
            var flac = transcodeOnce(m4a);
            jobs = ContainerWorkloads.joinedJobs(mp4, m4a, flac);
        }

        @Test
        @DisplayName("merge the MP4's video, copied unchanged, with the M4A's audio re-encoded as Opus")
        void merged() throws Exception {
            var output = ContainerWorkloads.read(run(jobs.getFirst()));
            assertEquals(List.of(Codec.H264, Codec.OPUS), output.tracks().stream().map(Track::codec).toList());
            var source = ContainerWorkloads.read(mp4);
            var sourceVideo = packetsOf(source, source.tracks().getFirst().id());
            var video = packetsOf(output, output.tracks().getFirst().id());
            assertEquals(sourceVideo.size(), video.size());
            for (var index = 0; index < video.size(); index++) {
                assertArrayEquals(sourceVideo.get(index).data(), video.get(index).data(), "frame " + index);
            }
            assertFalse(packetsOf(output, output.tracks().get(1).id()).isEmpty());
        }

        @Test
        @DisplayName("concatenate an M4A and a FLAC file of another rate into four seconds of AAC")
        void concatenatedAudio() throws Exception {
            var file = run(jobs.get(1));
            try (var demuxer = Containers.openDemuxer(MediaSource.of(file))) {
                assertEquals(List.of(Codec.AAC), demuxer.tracks().stream().map(Track::codec).toList());
                assertEquals(4_000_000, demuxer.durationMicros(), 100_000);
            }
        }

        @Test
        @DisplayName("concatenate an MP4 with itself into twice its frames of re-encoded video")
        void concatenatedVideo() throws Exception {
            var file = run(jobs.get(2));
            var source = ContainerWorkloads.read(mp4);
            var output = ContainerWorkloads.read(file);
            var video = (VideoTrack) output.tracks().stream().filter(track -> track.codec() == Codec.H264)
                    .findFirst().orElseThrow();
            assertEquals(90, Math.min(video.width(), video.height()));
            assertEquals(2 * packetsOf(source, source.tracks().getFirst().id()).size(),
                    packetsOf(output, video.id()).size());
            try (var demuxer = Containers.openDemuxer(MediaSource.of(file))) {
                assertEquals(4_000_000, demuxer.durationMicros(), 100_000);
            }
        }

        private static byte[] run(ContainerWorkloads.JoinedJob job) throws Exception {
            var sink = MediaSink.memory();
            Transcoder.transcode(job.inputs(), sink, job.options());
            return sink.toByteArray();
        }

        private static byte[] transcodeOnce(byte[] m4a) throws Exception {
            var sink = MediaSink.memory();
            Transcoder.transcode(MediaSource.of(m4a), sink, TranscodeOptions.of(OutputContainer.FLAC).toBuilder()
                    .audio(AudioTranscodeOptions.encode(Codec.FLAC).toBuilder().sampleRate(48000).build()).build());
            return sink.toByteArray();
        }
    }

    private static List<Packet> packetsOf(ContainerWorkloads.Tracks tracks, int trackId) {
        return tracks.packets().stream().filter(packet -> packet.trackId() == trackId).toList();
    }
}
