package com.github.auties00.smalt.subtitle;

import com.github.auties00.smalt.container.ContainerProbe;
import com.github.auties00.smalt.container.Containers;
import com.github.auties00.smalt.testkit.Conformance;
import com.github.auties00.smalt.track.Codec;
import com.github.auties00.smalt.track.Packet;
import com.github.auties00.smalt.track.Track;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.zip.DataFormatException;
import java.util.zip.Inflater;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * Checks SCTE 27 subtitles end to end: the transport stream demuxer's SCTE 27 track (message bodies, segments joined,
 * in-cue times across the wrap of the 32-bit clock, immediate messages, the display durations) and the pictures the
 * bitmap decoder draws, against the reference cues that the vector's generator writes from ANSI/SCTE 27
 * (tools/testdata/scte27/make-scte27.py). The structure of the stream is checked against ffprobe.
 */
@DisplayName("SCTE 27 subtitles")
class Scte27ConformanceTest {
    private static final String VECTOR = "smalt-scte27-subtitles.ts";

    /**
     * The first PES timestamp of the program, the origin of the timeline.
     */
    private static final long START = (1L << 32) - 3 * 90_000L;

    private static Track subtitles(ContainerProbe.Demuxed demuxed) {
        return demuxed.tracks().stream().filter(track -> track.codec() == Codec.SCTE27_SUBTITLE).findFirst()
                .orElseThrow(() -> new AssertionError("no SCTE 27 track"));
    }

    @Test
    @DisplayName("demuxes the subtitle messages of stream type 0x82 with their in-cue times and durations")
    void demuxes() throws Exception {
        var file = Conformance.vector(VECTOR);
        var probe = ContainerProbe.probe(file);
        var stream = probe.streams().stream().filter(candidate -> "0x101".equals(candidate.get("id"))).findFirst()
                .orElseThrow(() -> new AssertionError("ffprobe has no PID 0x101"));
        assertEquals("0x0082", stream.get("codec_tag"), "ffprobe's stream type");
        var demuxed = ContainerProbe.demux(file, Containers::openDemuxer);
        var track = subtitles(demuxed);
        assertEquals(0x101, track.id());
        assertEquals("eng", track.language().orElseThrow());
        var packets = demuxed.packetsOf(track);
        // the five messages, the one of a reserved display standard; the one whose CRC fails is dropped
        var times = new long[]{90_000, 180_000, 315_000, 405_000, 540_000, 810_000};
        var durations = new long[]{60 * 3003, 90 * 3003, 48 * 3003, Packet.UNKNOWN_DURATION, 50 * 3600,
                (120 * 3003) / 2};
        assertEquals(times.length, packets.size(), "packets");
        for (var index = 0; index < packets.size(); index++) {
            var packet = packets.get(index);
            assertEquals(times[index], packet.pts(), "packet " + index + " time");
            assertEquals(durations[index], packet.duration(), "packet " + index + " duration");
            assertEquals('e', packet.data()[0], "a message body starts with its language");
        }
        var segmented = packets.get(2).data();
        var bitmapLength = (segmented[10] & 0xFF) << 8 | (segmented[11] & 0xFF);
        assertTrue(segmented.length >= 12 + bitmapLength && bitmapLength > 1024, "the joined segments");
        var wrapped = (segmented[4] & 0xFFL) << 24 | (segmented[5] & 0xFFL) << 16 | (segmented[6] & 0xFFL) << 8
                | (segmented[7] & 0xFFL);
        assertEquals((START + 315_000) & 0xFFFFFFFFL, wrapped, "an in-cue time after the 32-bit wrap");
        assertTrue((packets.get(4).data()[3] & 0x40) != 0, "the immediate message");
    }

    @Test
    @DisplayName("draws the cues of the reference: cumulative display, frames, outlines, drop shadows, display standards")
    void decodes() throws Exception {
        var demuxed = ContainerProbe.demux(Conformance.vector(VECTOR), Containers::openDemuxer);
        var track = subtitles(demuxed);
        var decoder = new BitmapSubtitleDecoder(track);
        var cues = new ArrayList<BitmapCue>();
        for (var packet : demuxed.packetsOf(track)) {
            cues.addAll(decoder.decode(packet));
        }
        cues.addAll(decoder.flush());
        var reference = reference();
        assertEquals(reference.size(), cues.size(), "cues");
        for (var index = 0; index < cues.size(); index++) {
            var expected = reference.get(index);
            var actual = cues.get(index);
            var label = "cue " + index;
            assertEquals(expected.start(), actual.startMicros(), label + " start");
            assertEquals(expected.end(), actual.endMicros(), label + " end");
            assertEquals(expected.width(), actual.canvasWidth(), label + " canvas width");
            assertEquals(expected.height(), actual.canvasHeight(), label + " canvas height");
            assertEquals(expected.regions().size(), actual.regions().size(), label + " pictures");
            for (var region = 0; region < expected.regions().size(); region++) {
                var want = expected.regions().get(region);
                var got = actual.regions().get(region);
                var where = label + " picture " + region;
                assertArrayEquals(new int[]{want.x(), want.y(), want.width(), want.height()},
                        new int[]{got.x(), got.y(), got.width(), got.height()}, where + " geometry");
                assertPixels(want.rgba(), got, where);
            }
        }
    }

    /**
     * Compares a picture with the reference pixels: the alpha exactly, the color samples within one level (the
     * reference converts Y'CbCr in floating point, the decoder in fixed point).
     */
    private static void assertPixels(byte[] expected, BitmapRegion region, String label) {
        var picture = region.picture();
        var row = picture.width() * 4;
        for (var y = 0; y < picture.height(); y++) {
            for (var x = 0; x < row; x++) {
                var want = expected[y * row + x] & 0xFF;
                var got = picture.pixels()[y * picture.stride() + x] & 0xFF;
                var tolerance = x % 4 == 3 || want == 0 && (expected[y * row + x - x % 4 + 3] & 0xFF) == 0 ? 0 : 1;
                if (Math.abs(want - got) > tolerance) {
                    fail(label + ": pixel " + x / 4 + "," + y + " sample " + x % 4 + " is " + got + ", expected " + want);
                }
            }
        }
    }

    private record Region(int x, int y, int width, int height, byte[] rgba) {
    }

    private record Cue(long start, long end, int width, int height, List<Region> regions) {
    }

    /**
     * Reads the reference cues the generator wrote beside the vector.
     */
    private static List<Cue> reference() throws IOException {
        var cues = new ArrayList<Cue>();
        var number = -1;
        for (var line : Files.readAllLines(Conformance.vector("smalt-scte27-subtitles.tsv"))) {
            if (line.startsWith("#") || line.isBlank()) {
                continue;
            }
            var fields = line.split("\t");
            var cue = Integer.parseInt(fields[0]);
            if (cue != number) {
                cues.add(new Cue(Long.parseLong(fields[1]), Long.parseLong(fields[2]), Integer.parseInt(fields[3]),
                        Integer.parseInt(fields[4]), new ArrayList<>()));
                number = cue;
            }
            cues.getLast().regions().add(new Region(Integer.parseInt(fields[5]), Integer.parseInt(fields[6]),
                    Integer.parseInt(fields[7]), Integer.parseInt(fields[8]), inflate(Base64.getDecoder()
                    .decode(fields[9]))));
        }
        return cues;
    }

    private static byte[] inflate(byte[] data) {
        var inflater = new Inflater();
        try {
            inflater.setInput(data);
            var out = new ByteArrayOutputStream();
            var buffer = new byte[8192];
            while (!inflater.finished()) {
                var count = inflater.inflate(buffer);
                if (count == 0 && inflater.needsInput()) {
                    throw new UncheckedIOException(new IOException("a truncated reference picture"));
                }
                out.write(buffer, 0, count);
            }
            return out.toByteArray();
        } catch (DataFormatException exception) {
            throw new UncheckedIOException(new IOException(exception));
        } finally {
            inflater.end();
        }
    }
}
