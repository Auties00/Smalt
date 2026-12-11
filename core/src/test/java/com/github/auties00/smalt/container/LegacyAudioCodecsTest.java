package com.github.auties00.smalt.container;

import com.github.auties00.smalt.io.MediaSource;
import com.github.auties00.smalt.testkit.Conformance;
import com.github.auties00.smalt.testkit.Oracle;
import com.github.auties00.smalt.track.AudioTrack;
import com.github.auties00.smalt.track.Codec;
import com.github.auties00.smalt.track.Packet;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Checks how the containers identify the legacy lossy codecs that have a {@link Codec} constant but whose bitstreams
 * the demuxers only carry: Nellymoser in FLV (sound formats 4, 5 and 6, FFmpeg's encodes of
 * {@code tools/testdata/nellymoser/make-vectors.sh} and the FATE sample), written back by the FLV muxer, and QDesign
 * Music 1 and 2 in QuickTime (the FATE samples {@code qdmc/rumcoke.mov}, whose frames the classic sound description
 * states in samples per packet and bytes per frame, and {@code qdm2/subpacket12.mov}). The packets are compared with
 * ffprobe's.
 */
@DisplayName("legacy lossy audio codecs in containers")
class LegacyAudioCodecsTest {
    private record Demuxed(AudioTrack track, List<Packet> packets) {
    }

    private static Demuxed demux(byte[] file) throws IOException, InterruptedException {
        try (var demuxer = Containers.openDemuxer(MediaSource.of(file))) {
            var track = (AudioTrack) demuxer.tracks().stream().filter(candidate -> candidate instanceof AudioTrack)
                    .findFirst().orElseThrow();
            var packets = new ArrayList<Packet>();
            for (var packet = demuxer.read(); packet != null; packet = demuxer.read()) {
                if (packet.trackId() == track.id()) {
                    packets.add(packet);
                }
            }
            return new Demuxed(track, packets);
        }
    }

    private static byte[] read(Path file) {
        try {
            return Files.readAllBytes(file);
        } catch (IOException exception) {
            throw new UncheckedIOException(exception);
        }
    }

    /**
     * Returns ffprobe's packets of the first audio stream, one {@code size,duration} pair per packet.
     */
    private static List<long[]> ffprobePackets(Path file) {
        Oracle.assume(Oracle.Tool.FFPROBE);
        var text = new String(Oracle.run(Oracle.Tool.FFPROBE, Duration.ofMinutes(1), List.of("-v", "error",
                "-select_streams", "a:0", "-show_entries", "packet=size,duration", "-of", "csv=p=0",
                file.toString())), StandardCharsets.UTF_8);
        var packets = new ArrayList<long[]>();
        for (var line : text.strip().split("\\R")) {
            var fields = line.split(",");
            packets.add(new long[]{Long.parseLong(fields[1].strip()), fields[0].strip().equals("N/A") ? -1
                    : Long.parseLong(fields[0].strip())});
        }
        return packets;
    }

    @ParameterizedTest(name = "{0}")
    @CsvSource({
            "nellymoser-ffmpeg-8000.flv, 8000",
            "nellymoser-ffmpeg-11025.flv, 11025",
            "nellymoser-ffmpeg-16000.flv, 16000",
            "nellymoser-ffmpeg-22050.flv, 22050",
            "nellymoser-ffmpeg-44100.flv, 44100",
            "fate-nellymoser-nellymoser.flv, 22050"
    })

    private static int firstAudioByte(byte[] flv) {
        var position = 13;
        while (position + 11 < flv.length) {
            var size = (flv[position + 1] & 0xFF) << 16 | (flv[position + 2] & 0xFF) << 8 | flv[position + 3] & 0xFF;
            if (flv[position] == 8) {
                return flv[position + 11] & 0xFF;
            }
            position += 11 + size + 4;
        }
        throw new AssertionError("no audio tag");
    }

    @ParameterizedTest(name = "{0}")
    @CsvSource({
            "fate-qdm2-subpacket12.mov, QDM2, 44100, 1",
            "fate-qdmc-rumcoke.mov, QDMC, 44100, 2"
    })
    @DisplayName("QuickTime: reads QDesign Music with its wave atom and ffprobe's packets")
    void quickTimeQDesign(String name, Codec codec, int rate, int channels) throws IOException, InterruptedException {
        var file = Conformance.vector(name);
        var demuxed = demux(read(file));
        var track = demuxed.track();
        assertEquals(codec, track.codec());
        assertEquals(rate, track.sampleRate());
        assertEquals(channels, track.layout().orElseThrow().channels());
        // the configuration is the body of the wave atom: frma naming the codec, then QDCA
        var config = track.codecConfig().orElseThrow();
        assertArrayEquals(new byte[]{0, 0, 0, 12, 'f', 'r', 'm', 'a'}, Arrays.copyOf(config, 8));
        assertEquals(codec.name(), new String(config, 8, 4, StandardCharsets.US_ASCII));
        assertEquals("QDCA", new String(config, 16, 4, StandardCharsets.US_ASCII));
        var reference = ffprobePackets(file);
        assertEquals(reference.size(), demuxed.packets().size(), "packets");
        for (var index = 0; index < reference.size(); index++) {
            var packet = demuxed.packets().get(index);
            assertEquals(reference.get(index)[0], packet.data().length, "size of packet " + index);
            // ffprobe trims the last packet to the edit list
            if (index + 1 < reference.size()) {
                assertEquals(reference.get(index)[1], packet.duration(), "duration of packet " + index);
            }
        }
    }
}
