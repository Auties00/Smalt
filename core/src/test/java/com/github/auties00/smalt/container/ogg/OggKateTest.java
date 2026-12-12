package com.github.auties00.smalt.container.ogg;

import com.github.auties00.smalt.container.MuxSupport;
import com.github.auties00.smalt.container.matroska.MatroskaDemuxer;
import com.github.auties00.smalt.container.matroska.MatroskaMuxer;
import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.io.MediaSource;
import com.github.auties00.smalt.testkit.Conformance;
import com.github.auties00.smalt.track.Codec;
import com.github.auties00.smalt.track.DataTrack;
import com.github.auties00.smalt.track.Packet;
import com.github.auties00.smalt.track.Track;
import java.io.IOException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Reads the Ogg Kate streams libkate's kateenc wrote and checks the track, the packets and their times against the
 * {@code S_KATE} files mkvmerge made of the same streams: the Xiph-laced headers of the {@code CodecPrivate}, the
 * block of each data packet, its timestamp and its {@code BlockDuration}.
 */
@DisplayName("Ogg Kate")
class OggKateTest {
    private record Read(Track track, List<Packet> packets, Map<String, String> metadata) {
    }

    private static Read ogg(String vector) throws IOException, MediaException, InterruptedException {
        try (var demuxer = new OggDemuxer(MediaSource.of(Conformance.vector(vector)))) {
            var packets = new ArrayList<Packet>();
            for (var packet = demuxer.read(); packet != null; packet = demuxer.read()) {
                packets.add(packet);
            }
            return new Read(demuxer.tracks().getFirst(), packets, demuxer.metadata());
        }
    }

    private static Read mkv(byte[] file) throws IOException, MediaException, InterruptedException {
        try (var demuxer = new MatroskaDemuxer(MediaSource.of(file))) {
            var packets = new ArrayList<Packet>();
            for (var packet = demuxer.read(); packet != null; packet = demuxer.read()) {
                packets.add(packet);
            }
            return new Read(demuxer.tracks().getFirst(), packets, demuxer.metadata());
        }
    }

    private static byte[] bytes(String vector) throws IOException {
        return java.nio.file.Files.readAllBytes(Conformance.vector(vector));
    }

    /**
     * Asserts that two Kate tracks carry the same packets at the same times, in microseconds.
     */
    private static void assertSameStream(Read expected, Read actual) {
        assertEquals(expected.packets().size(), actual.packets().size(), "packet count");
        for (var index = 0; index < expected.packets().size(); index++) {
            var want = expected.packets().get(index);
            var got = actual.packets().get(index);
            assertArrayEquals(want.data(), got.data(), "packet " + index);
            assertEquals(expected.track().timeBase().toMicros(want.pts()), actual.track().timeBase().toMicros(got.pts()),
                    "the start of packet " + index);
            assertEquals(expected.track().timeBase().toMicros(want.duration()),
                    actual.track().timeBase().toMicros(got.duration()), "the duration of packet " + index);
        }
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"smalt-kate-srt", "smalt-kate-granule"})
    @DisplayName("reads the headers, packets and times mkvmerge stores as S_KATE")
    void matchesMkvmerge(String name) throws IOException, MediaException, InterruptedException {
        var ogg = ogg(name + ".ogg");
        var mkv = mkv(bytes(name + ".mkv"));
        var track = assertInstanceOf(DataTrack.class, ogg.track());
        assertEquals(Codec.KATE, track.codec());
        assertEquals(Codec.KATE, mkv.track().codec());
        assertArrayEquals(mkv.track().codecConfig().orElseThrow(), track.codecConfig().orElseThrow(),
                "the Xiph-laced headers mkvmerge stores as CodecPrivate");
        assertSameStream(mkv, ogg);
    }

    @Test
    @DisplayName("reads the language, the comments and the overlapping events of an SRT conversion")
    void srt() throws IOException, MediaException, InterruptedException {
        var ogg = ogg("smalt-kate-srt.ogg");
        assertEquals("eng", ogg.track().language().orElseThrow());
        assertTrue(ogg.metadata().getOrDefault("ENCODER", "").startsWith("kateenc"), ogg.metadata().toString());
        var text = ogg.packets().stream().filter(packet -> packet.data()[0] == 0).toList();
        assertEquals(List.of(500_000L, 1_500_000L, 5_000_000L), text.stream()
                .map(packet -> ogg.track().timeBase().toMicros(packet.pts())).toList(), "the starts of the cues");
        assertEquals(List.of(1_500_000L, 1_750_000L, 1_000_000L), text.stream()
                .map(packet -> ogg.track().timeBase().toMicros(packet.duration())).toList(), "their durations");
        assertTrue(new String(text.get(1).data(), StandardCharsets.UTF_8).contains("Overlapping second"));
        assertEquals(0x7F, ogg.packets().getLast().data()[0] & 0xFF, "the end packet comes last");
    }

    @Test
    @DisplayName("remuxes an Ogg Kate stream into the S_KATE track mkvmerge writes")
    void remux() throws Exception {
        var ogg = ogg("smalt-kate-granule.ogg");
        var remuxed = mkv(MuxSupport.toMemory(List.of(ogg.track()), ogg.packets(), MatroskaMuxer::new));
        var reference = mkv(bytes("smalt-kate-granule.mkv"));
        assertEquals(Codec.KATE, remuxed.track().codec());
        assertArrayEquals(reference.track().codecConfig().orElseThrow(), remuxed.track().codecConfig().orElseThrow());
        assertSameStream(reference, remuxed);
    }
}
