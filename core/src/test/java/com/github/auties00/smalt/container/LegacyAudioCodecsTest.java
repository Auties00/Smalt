package com.github.auties00.smalt.container;

import com.github.auties00.smalt.exception.MediaException;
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
 * the demuxers only carry: QDesign Music 1 and 2 in QuickTime (the FATE samples {@code qdmc/rumcoke.mov}, whose frames
 * the classic sound description states in samples per packet and bytes per frame, and {@code qdm2/subpacket12.mov}).
 * The packets are compared with ffprobe's.
 */
@DisplayName("legacy lossy audio codecs in containers")
class LegacyAudioCodecsTest {
    private record Demuxed(AudioTrack track, List<Packet> packets) {
    }

    private static Demuxed demux(byte[] file) throws IOException, MediaException, InterruptedException {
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

    private static byte[] read(Path file) throws IOException {
        return Files.readAllBytes(file);
    }

    /**
     * Returns ffprobe's packets of the first audio stream, one {@code size,duration} pair per packet.
     */
    private static List<long[]> ffprobePackets(Path file) throws IOException {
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
            "fate-qdm2-subpacket12.mov, QDM2, 44100, 1",
            "fate-qdmc-rumcoke.mov, QDMC, 44100, 2"
    })
    @DisplayName("QuickTime: reads QDesign Music with its wave atom and ffprobe's packets")
    void quickTimeQDesign(String name, Codec codec, int rate, int channels) throws IOException, MediaException,
            InterruptedException {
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
