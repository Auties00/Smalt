package com.github.auties00.smalt.container;

import com.github.auties00.smalt.audio.AudioReader;
import com.github.auties00.smalt.container.mp4.Mp4Muxer;
import com.github.auties00.smalt.io.MediaSource;
import com.github.auties00.smalt.testkit.Fixtures;
import com.github.auties00.smalt.track.AudioTrack;
import com.github.auties00.smalt.track.Packet;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Random;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** Covers how many samples are read where a file counts them itself and holds more, or only other bytes behind them. */
@DisplayName("counts of samples a file states")
class StatedCountsTest {
    private static long samples(byte[] file) throws Exception {
        try (var reader = AudioReader.open(MediaSource.of(file))) {
            var count = 0L;
            for (var block = reader.read(); block != null; block = reader.read()) {
                count += block.frames();
            }
            return count;
        }
    }

    @ParameterizedTest(name = "{0} bytes, random: {1}")
    @CsvSource({"0, false", "500, false", "4096, false", "4096, true", "100000, false", "100000, true"})
    @DisplayName("bytes that are no frames behind an MP3 leave its end padding off")
    void mp3Junk(int count, boolean random) throws Exception {
        var file = Fixtures.read(Fixtures.tone("mp3", 440, 44_100, 2, 1, List.of("-c:a", "libmp3lame")));
        var junk = new byte[count];
        if (random) {
            new Random(7).nextBytes(junk);
        }
        var longer = Arrays.copyOf(file, file.length + count);
        System.arraycopy(junk, 0, longer, file.length, count);
        assertEquals(44_100, samples(longer));
    }

    @Test
    @DisplayName("a second MP3 behind the counted one is sound")
    void mp3Joined() throws Exception {
        var file = Fixtures.read(Fixtures.tone("mp3", 440, 44_100, 2, 1, List.of("-c:a", "libmp3lame", "-id3v2_version", "0")));
        var joined = Arrays.copyOf(file, 2 * file.length);
        System.arraycopy(file, 0, joined, file.length, file.length);
        // with the padding between the two and the frame that held the count of the second
        assertEquals(88_200 + 2 * 1152, samples(joined), 2 * 1152);
    }

    @Test
    @DisplayName("a FLAC that holds more than its header counts is read whole, also behind the count")
    void flacCount() throws Exception {
        var file = Fixtures.read(Fixtures.tone("flac", 440, 48_000, 2, 1, List.of("-c:a", "flac")));
        // the low 32 bits of the count lie at the end of the sizes of the STREAMINFO
        java.nio.ByteBuffer.wrap(file).putInt(8 + 14, 20_000);
        assertEquals(48_000, samples(file));
        try (var reader = AudioReader.open(MediaSource.of(file))) {
            reader.seek(750_000);
            var rest = 0L;
            for (var block = reader.read(); block != null; block = reader.read()) {
                rest += block.frames();
            }
            assertEquals(12_000, rest);
        }
    }

    @Test
    @DisplayName("a pause of one millisecond stays where another sample is a little short")
    void smallPause() throws Exception {
        var source = MuxSupport.demux(Fixtures.read(Fixtures.tone("m4a", 440, 48_000, 2, 1, List.of("-c:a", "aac"))));
        var packets = new ArrayList<Packet>();
        var time = 0L;
        for (var index = 0; index < source.order().size(); index++) {
            packets.add(source.order().get(index).withTiming(time, time, 1024));
            time += index == 10 ? 1024 + 48 : index == 25 ? 1024 - 20 : 1024;
        }
        // without a length, which would leave out the end that the pause moves
        var track = ((AudioTrack) source.tracks().getFirst()).toBuilder().duration(-1).build();
        var even = source.order().stream().map(packet -> packet.withTiming(packet.pts(), packet.dts(), 1024)).toList();
        assertEquals(samples(MuxSupport.toMemory(List.of(track), even, Mp4Muxer::new)) + 48,
                samples(MuxSupport.toMemory(List.of(track), packets, Mp4Muxer::new)));
    }
}
