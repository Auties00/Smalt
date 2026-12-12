package com.github.auties00.smalt.container.ts;

import com.github.auties00.smalt.container.ContainerProbe;
import com.github.auties00.smalt.container.MuxSupport;
import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.io.MediaSink;
import com.github.auties00.smalt.testkit.Conformance;
import com.github.auties00.smalt.testkit.Fixtures;
import com.github.auties00.smalt.testkit.Oracle;
import com.github.auties00.smalt.track.Codec;
import com.github.auties00.smalt.track.DataTrack;
import com.github.auties00.smalt.track.Packet;
import com.github.auties00.smalt.track.Rational;
import com.github.auties00.smalt.track.Track;
import java.io.IOException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import java.io.ByteArrayOutputStream;
import java.nio.file.Files;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Covers the carriages {@link TsMuxer} writes beyond the classic stream types: AAC in LOAS/LATM ({@code 0x11}) and
 * synchronous SMPTE KLV metadata ({@code 0x15}, MISB ST 1402), each checked against ffprobe's packets, ffmpeg's
 * decoding and a round trip through ffmpeg's muxer.
 */
@DisplayName("MPEG-TS LATM and KLV muxing")
class TsCarriageTest {
    @Test
    @DisplayName("writes AAC as LOAS/LATM that ffmpeg decodes as the ADTS carriage, and reads it back")
    void latm() throws Exception {
        var adts = TsTesting.tone("aac", 48_000, 2, 3, List.of("-c:a", "aac", "-b:a", "96k", "-f", "adts"));
        var source = MuxSupport.demux(Fixtures.read(adts));
        var latmOptions = TsMuxerOptions.builder().aacFraming(TsMuxerOptions.AacFraming.LATM).build();
        var latm = MuxSupport.toMemory(source.tracks(), source.order(), sink -> new TsMuxer(sink, latmOptions));
        var plain = MuxSupport.toMemory(source.tracks(), source.order(), TsMuxer::new);
        var latmFile = TsTesting.save("latm.ts", latm);
        var plainFile = TsTesting.save("latm-reference.ts", plain);
        var probe = ContainerProbe.probe(latmFile);
        assertEquals("aac_latm", probe.streams().getFirst().codecName());
        assertEquals(TsTesting.decodedMd5(plainFile, "a"), TsTesting.decodedMd5(latmFile, "a"));
        assertEquals("", TsTesting.decodeWarnings(TsTesting.ffmpegPath(latmFile)).strip());
        var demuxed = TsTesting.demux(latm);
        assertEquals(Codec.AAC, demuxed.tracks().getFirst().codec());
        assertArrayEquals(source.tracks().getFirst().codecConfig().orElseThrow(),
                demuxed.tracks().getFirst().codecConfig().orElseThrow());
        MuxSupport.assertSamePayloads(source, demuxed, Map.of(source.tracks().getFirst().id(),
                demuxed.tracks().getFirst().id()));
        // every PES packet opens with a frame carrying the StreamMuxConfig (useSameStreamMux 0), so that decoding can
        // start at any of them
        var starts = 0;
        for (var packet : TsTesting.packets(latm, 188, 0)) {
            if (TsTesting.pid(packet) == 0x100 && (packet[1] & 0x40) != 0) {
                var payload = (packet[3] & 0x20) != 0 ? 5 + (packet[4] & 0xFF) : 4;
                var frame = payload + 9 + (packet[payload + 8] & 0xFF);
                assertEquals(0x56, packet[frame] & 0xFF, "LOAS sync word");
                assertEquals(0, packet[frame + 3] & 0x80, "useSameStreamMux of the first frame");
                starts++;
            }
        }
        assertTrue(starts > 10);
    }

    @Test
    @DisplayName("refuses SAMPLE-AES for AAC in LATM")
    void latmSampleAes() throws IOException, MediaException, InterruptedException {
        var source = MuxSupport.demux(Fixtures.read(TsTesting.tone("aac", 48_000, 2, 1,
                List.of("-c:a", "aac", "-f", "adts"))));
        var options = TsMuxerOptions.builder().aacFraming(TsMuxerOptions.AacFraming.LATM)
                .sampleAes(new byte[16], new byte[16]).build();
        try (var muxer = new TsMuxer(MediaSink.memory(), options)) {
            assertThrows(IllegalArgumentException.class, () -> muxer.addTrack(source.tracks().getFirst()));
        }
    }

    /** Returns a MISB ST 0601 local set of a time stamp and a platform heading, a valid KLV item. */
    static byte[] klvItem(long micros, int heading) {
        var out = new ByteArrayOutputStream();
        out.writeBytes(new byte[]{0x06, 0x0E, 0x2B, 0x34, 0x02, 0x0B, 0x01, 0x01, 0x0E, 0x01, 0x03, 0x01, 0x01, 0x00,
                0x00, 0x00});
        out.write(14);
        out.write(2);
        out.write(8);
        for (var shift = 56; shift >= 0; shift -= 8) {
            out.write((int) (micros >>> shift) & 0xFF);
        }
        out.write(5);
        out.write(2);
        out.write(heading >> 8);
        out.write(heading & 0xFF);
        return out.toByteArray();
    }

    @Test
    @DisplayName("writes synchronous KLV metadata that ffmpeg extracts and copies, and reads ffmpeg's copy back")
    void klv() throws Exception {
        var av = MuxSupport.demux(Fixtures.read(TsTesting.av("ts", 2, List.of("-c:v", "libx264", "-preset",
                "ultrafast", "-an", "-f", "mpegts"))));
        var video = av.tracks().getFirst();
        Track klv = DataTrack.builder().id(77).timeBase(Rational.timeBaseOf(90_000)).handler("klv").build();
        var items = new ArrayList<byte[]>();
        var packets = new ArrayList<>(av.order());
        for (var index = 0; index < 20; index++) {
            var item = klvItem(1_700_000_000_000_000L + index * 100_000L, index * 1000);
            items.add(item);
            packets.add(new Packet(77, item, index * 9_000L, index * 9_000L, 9_000, true));
        }
        packets.sort(Comparator.comparingLong(packet -> (packet.trackId() == 77 ? klv : video).timeBase()
                .toMicros(packet.dts() != Packet.NO_TIMESTAMP ? packet.dts() : packet.pts())));
        var output = MuxSupport.toMemory(List.of(video, klv), packets, TsMuxer::new);
        var file = TsTesting.save("klv.ts", output);
        var probe = ContainerProbe.probe(file);
        assertEquals("klv", probe.streams().get(1).codecName());
        var expected = new ByteArrayOutputStream();
        for (var element : items) {
            expected.writeBytes(element);
        }
        var extracted = Oracle.run(Oracle.Tool.FFMPEG, Duration.ofMinutes(1), List.of("-v", "error", "-i",
                file.toString(), "-map", "0:d", "-c", "copy", "-f", "data", "-"));
        assertArrayEquals(expected.toByteArray(), extracted, "ffmpeg extracts the KLV items without the cell headers");
        var demuxed = TsTesting.demux(output);
        var track = (DataTrack) demuxed.tracks().get(1);
        assertEquals("klv", track.handler().orElseThrow());
        var read = demuxed.packetsOf(track);
        assertEquals(items.size(), read.size());
        for (var index = 0; index < items.size(); index++) {
            assertArrayEquals(items.get(index), read.get(index).data());
            assertEquals(index * 9_000L, read.get(index).pts() - read.getFirst().pts(), "presentation time " + index);
        }
        var copied = Fixtures.ffmpeg("ts", List.of("-i", file.toString()), List.of("-map", "0", "-c", "copy",
                "-f", "mpegts"));
        var again = TsTesting.demux(Files.readAllBytes(copied));
        var copiedTrack = (DataTrack) again.tracks().stream().filter(t -> t instanceof DataTrack).findFirst()
                .orElseThrow();
        assertEquals("klv", copiedTrack.handler().orElseThrow());
        var copiedData = new ByteArrayOutputStream();
        again.packetsOf(copiedTrack).forEach(packet -> copiedData.writeBytes(packet.data()));
        assertArrayEquals(expected.toByteArray(), copiedData.toByteArray(), "the KLV of ffmpeg's copy");
    }

    @Test
    @DisplayName("strips the metadata access unit cells of a synchronous KLV payload only when they span it exactly")
    void cells() {
        var cell = new byte[]{0, 1, (byte) 0xDF, 0, 2, 0x10, 0x11, 3, 4, (byte) 0xDF, 0, 1, 0x12};
        assertArrayEquals(new byte[]{0x10, 0x11, 0x12}, PesParser.cellData(cell, 0, cell.length));
        assertEquals(null, PesParser.cellData(cell, 0, cell.length - 1));
        assertEquals(null, PesParser.cellData(cell, 0, 0));
        var raw = klvItem(0, 0);
        assertEquals(null, PesParser.cellData(raw, 0, raw.length), "a bare KLV item is not a run of cells");
    }
}
