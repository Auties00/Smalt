package com.github.auties00.smalt.transcode;

import com.github.auties00.smalt.container.ContainerProbe;
import com.github.auties00.smalt.container.MuxSupport;
import com.github.auties00.smalt.io.MediaSink;
import com.github.auties00.smalt.io.MediaSource;
import com.github.auties00.smalt.testkit.Fixtures;
import com.github.auties00.smalt.track.TrackKind;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Covers a kept range that holds pictures and no sound.
 */
@DisplayName("range without sound")
class EmptySoundTest {
    @Test
    @DisplayName("the result lists the tracks the file holds, and no other")
    void listsWhatTheFileHolds() throws Exception {
        var input = Fixtures.ffmpeg("mkv", List.of("-f", "lavfi", "-i", "testsrc2=size=64x48:rate=25", "-itsoffset", "2",
                "-f", "lavfi", "-i", "sine=frequency=440:sample_rate=48000"), List.of("-t", "4", "-c:v", "libx264", "-g",
                "25", "-c:a", "aac"));
        var sink = MediaSink.memory();
        var result = Transcoder.transcode(MediaSource.of(input), sink, TranscodeOptions.remux(OutputContainer.MP4).toBuilder()
                .range(0, 1_000_000).build());
        var probe = ContainerProbe.probe(MuxSupport.save("range-without-sound.mp4", sink.toByteArray()));
        assertEquals(List.of("video"), probe.streams().stream().map(stream -> stream.fields().get("codec_type")).toList());
        assertEquals(List.of(TrackKind.VIDEO), result.streams().stream().map(stream -> stream.track().kind()).toList());
    }
}
