package com.github.auties00.smalt.container;

import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.testkit.Conformance;
import com.github.auties00.smalt.testkit.Fixtures;
import com.github.auties00.smalt.testkit.Oracle;
import com.github.auties00.smalt.track.Codec;
import com.github.auties00.smalt.track.Packet;
import com.github.auties00.smalt.track.VideoTrack;
import com.github.auties00.smalt.video.VideoDecoders;
import java.io.IOException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Covers the editing codecs no Smalt artifact decodes, which have no public specification: Apple Intermediate Codec,
 * Apple Pixlet and NotchLC. Their tracks are identified and demuxed packet for packet as ffmpeg
 * demuxes them; a decoder is refused with an error naming the codec. The files are FFmpeg FATE samples.
 */
@DisplayName("Editing codecs without a decoder")
class EditingCodecsTest {
    /**
     * A FATE sample of a codec.
     *
     * @param vector the hosted file
     * @param codec the codec of its first video track
     * @param width the picture width
     * @param height the picture height
     */
    enum Sample {
        AIC("mov-fate-aic_odd_dimensions.mov", Codec.AIC, 481, 241),
        PIXLET("mov-fate-pixlet_rgb.mov", Codec.PIXLET, 13, 9),
        NOTCHLC("mov-fate-notchlc-rgb-format2.mov", Codec.NOTCHLC, 64, 64);

        private final String vector;

        private final Codec codec;

        private final int width;

        private final int height;

        Sample(String vector, Codec codec, int width, int height) {
            this.vector = vector;
            this.codec = codec;
            this.width = width;
            this.height = height;
        }
    }

    /** Returns the size and MD5 of every packet of the first video stream, as ffmpeg's framemd5 muxer lists them. */
    private static List<String> ffmpegPackets(Path file) throws IOException {
        var output = new String(Oracle.run(Oracle.Tool.FFMPEG, Duration.ofMinutes(2), List.of("-v", "error", "-i",
                file.toString(), "-map", "0:v:0", "-c", "copy", "-f", "framemd5", "-")), StandardCharsets.US_ASCII);
        var packets = new ArrayList<String>();
        for (var line : output.split("\n")) {
            if (line.isBlank() || line.startsWith("#")) {
                continue;
            }
            var fields = line.split(",");
            packets.add(fields[4].trim() + " " + fields[5].trim());
        }
        return packets;
    }

    /** Returns the size and MD5 of each packet, as {@link #ffmpegPackets} lists them. */
    private static List<String> smaltPackets(List<Packet> packets) {
        var out = new ArrayList<String>();
        for (var packet : packets) {
            try {
                var md5 = java.security.MessageDigest.getInstance("MD5").digest(packet.data());
                out.add(packet.data().length + " " + HexFormat.of().formatHex(md5));
            } catch (java.security.NoSuchAlgorithmException exception) {
                throw new AssertionError(exception);
            }
        }
        return out;
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(Sample.class)
    @DisplayName("demuxes every packet as ffmpeg does and refuses to decode, naming the codec")
    void demux(Sample sample) throws IOException, MediaException, InterruptedException {
        var file = Conformance.vector(sample.vector);
        var demuxed = MuxSupport.demux(Fixtures.read(file));
        var track = (VideoTrack) demuxed.tracks().stream().filter(candidate -> candidate instanceof VideoTrack video
                && video.codec() != Codec.UNKNOWN_VIDEO).findFirst().orElseThrow();
        assertEquals(sample.codec, track.codec());
        assertEquals(sample.width, track.width());
        assertEquals(sample.height, track.height());
        var packets = demuxed.packetsOf(track);
        assertFalse(packets.isEmpty());
        assertEquals(ffmpegPackets(file), smaltPackets(packets));
        assertFalse(VideoDecoders.isSupported(sample.codec));
        var refusal = assertThrows(MediaException.Unsupported.class, () -> VideoDecoders.create(track));
        assertTrue(refusal.getMessage().contains(sample.codec.displayName()), refusal.getMessage());
    }
}
