package com.github.auties00.smalt.audio.mp3;

import com.github.auties00.smalt.audio.AudioReader;
import com.github.auties00.smalt.audio.AudioStreamDecoder;
import com.github.auties00.smalt.audio.AudioStreamDecoderOptions;
import com.github.auties00.smalt.audio.AudioWriter;
import com.github.auties00.smalt.audio.AudioWriterOptions;
import com.github.auties00.smalt.audio.ChannelLayout;
import com.github.auties00.smalt.container.Containers;
import com.github.auties00.smalt.io.MediaSink;
import com.github.auties00.smalt.io.MediaSource;
import com.github.auties00.smalt.track.AudioTrack;
import com.github.auties00.smalt.track.Codec;
import com.github.auties00.smalt.transcode.OutputContainer;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.Arrays;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Checks that MP3 in Matroska, whose millisecond timestamps round each 1152-sample frame, seeks near its target and
 * still returns exactly the samples a decode from the start returns: a rounded timestamp names its frame.
 */
@DisplayName("MP3 in Matroska seeking")
class Mp3MatroskaSeekTest {
    private static float[] drain(AudioReader reader) throws Exception {
        var all = new float[0];
        var count = 0;
        for (var block = reader.read(); block != null; block = reader.read()) {
            if (count + block.frames() > all.length) {
                all = Arrays.copyOf(all, Math.max(2 * all.length, count + block.frames()));
            }
            System.arraycopy(block.planes()[0], 0, all, count, block.frames());
            count += block.frames();
        }
        return Arrays.copyOf(all, count);
    }

    @Test
    @DisplayName("restarts near the target and returns the samples of a decode from the start")
    void nearTarget() throws Exception {
        var rate = 44_100;
        var frames = rate * 10;
        var samples = new float[frames];
        for (var index = 0; index < frames; index++) {
            samples[index] = (float) (0.3 * Math.sin(2 * Math.PI * 440 * index / rate)
                    + 0.1 * Math.sin(2 * Math.PI * 3_100 * index / rate));
        }
        var sink = MediaSink.memory();
        try (var writer = AudioWriter.open(sink, OutputContainer.MATROSKA, AudioWriterOptions.of(rate,
                ChannelLayout.MONO).toBuilder().codec(Codec.MP3).build())) {
            for (var offset = 0; offset < frames; offset += 4096) {
                var count = Math.min(4096, frames - offset);
                writer.write(new com.github.auties00.smalt.audio.AudioBuffer(ChannelLayout.MONO, rate,
                        new float[][]{Arrays.copyOfRange(samples, offset, offset + count)}, count));
            }
            writer.finish();
        }
        var bytes = sink.toByteArray();
        try (var demuxer = Containers.openDemuxer(MediaSource.of(bytes))) {
            var track = (AudioTrack) demuxer.tracks().getFirst();
            var timing = AudioStreamDecoder.measure(demuxer, track, AudioStreamDecoderOptions.defaults());
            assertTrue(timing.isExact(), "rounded timestamps name the frame");
            assertTrue(timing.seekMicros(8_000_000) > 7_000_000, "seeks near the target, not to the start");
        }
        float[] whole;
        try (var reader = AudioReader.open(MediaSource.of(bytes))) {
            whole = drain(reader);
        }
        for (var target : new long[]{1_000_000, 4_321_000, 8_000_000}) {
            try (var reader = AudioReader.open(MediaSource.of(bytes))) {
                reader.seek(target);
                var start = (int) Math.round(target * (double) rate / 1_000_000);
                assertArrayEquals(Arrays.copyOfRange(whole, start, whole.length), drain(reader), "seek to " + target);
            }
        }
    }
}
