package com.github.auties00.smalt.container.matroska;

import com.github.auties00.smalt.container.ContainerProbe;
import com.github.auties00.smalt.container.EncryptedFixtures;
import com.github.auties00.smalt.container.MuxSupport;
import com.github.auties00.smalt.internal.tags.EbmlIds;
import com.github.auties00.smalt.io.MediaSource;
import com.github.auties00.smalt.testkit.Conformance;
import com.github.auties00.smalt.testkit.Oracle;
import com.github.auties00.smalt.track.AudioTrack;
import com.github.auties00.smalt.track.Codec;
import com.github.auties00.smalt.track.DataTrack;
import com.github.auties00.smalt.track.Packet;
import com.github.auties00.smalt.track.Track;
import java.io.IOException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

import static com.github.auties00.smalt.container.matroska.EbmlWriter.binary;
import static com.github.auties00.smalt.container.matroska.EbmlWriter.block;
import static com.github.auties00.smalt.container.matroska.EbmlWriter.file;
import static com.github.auties00.smalt.container.matroska.EbmlWriter.floating;
import static com.github.auties00.smalt.container.matroska.EbmlWriter.master;
import static com.github.auties00.smalt.container.matroska.EbmlWriter.string;
import static com.github.auties00.smalt.container.matroska.EbmlWriter.uint;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Identifies the codecs of the Matroska registry that FFmpeg and mkvmerge write (MLP, TTA, RealAudio 1.0, RealVideo,
 * USF) in hosted files, checks their packets against ffmpeg's and that a remux keeps them, and identifies the other
 * registry codecs of hand-built files with the codec names ffprobe gives the same files.
 */
@DisplayName("Matroska codec identifiers")
class MatroskaCodecIdsTest {
    private record Read(List<Track> tracks, Map<Integer, List<Packet>> packets) {
    }

    private static Read read(byte[] file) throws IOException, InterruptedException {
        try (var demuxer = new MatroskaDemuxer(MediaSource.of(file))) {
            return new Read(demuxer.tracks(), EncryptedFixtures.packets(demuxer));
        }
    }

    private static byte[] bytes(String vector) {
        try {
            return java.nio.file.Files.readAllBytes(Conformance.vector(vector));
        } catch (java.io.IOException exception) {
            throw new java.io.UncheckedIOException(exception);
        }
    }

    @ParameterizedTest(name = "{0}")
    @CsvSource({
            "smalt-mkvcodec-mlp.mkv, MLP, mlp",
            "smalt-mkvcodec-tta.mkv, TTA, tta",
            "smalt-mkvcodec-ra144.mkv, RA_144, ra_144",
            "smalt-mkvcodec-rv10.mkv, RV10, rv10",
            "smalt-mkvcodec-rv20-lpcj.mkv, RV20, rv20",
    })
    @DisplayName("identifies the codec of FFmpeg's and mkvmerge's files, with the packets ffmpeg reads, and remuxes it")
    void hosted(String vector, Codec codec, String ffmpegName) throws Exception {
        var original = bytes(vector);
        var read = read(original);
        var track = read.tracks().getFirst();
        assertEquals(codec, track.codec());
        assertEquals(ffmpegName, codec.displayName());
        var hashes = EncryptedFixtures.ffmpegPacketHashes(Conformance.vector(vector), null, List.of());
        assertEquals(hashes.get(0), EncryptedFixtures.md5s(read.packets().get(track.id())), "the packets ffmpeg reads");
        if (codec == Codec.TTA) {
            assertEquals(16, ((AudioTrack) track).bitsPerSample(), "the BitDepth of a TTA track");
        }
        var packets = new ArrayList<Packet>();
        for (var element : read.packets().values()) {
            packets.addAll(element);
        }
        packets.sort(java.util.Comparator.comparingLong(packet -> read.tracks().stream()
                .filter(candidate -> candidate.id() == packet.trackId()).findFirst().orElseThrow().timeBase()
                .toMicros(packet.dts() != Packet.NO_TIMESTAMP ? packet.dts() : packet.pts())));
        var remuxed = MuxSupport.toMemory(read.tracks(), packets, MatroskaMuxer::new);
        var again = read(remuxed);
        assertEquals(codec, again.tracks().getFirst().codec());
        assertArrayEquals(track.codecConfig().orElse(null), again.tracks().getFirst().codecConfig().orElse(null));
        var probe = ContainerProbe.probe(MuxSupport.save("codec-id-" + vector, remuxed));
        assertEquals(ffmpegName, probe.streams().getFirst().codecName(), "the codec ffprobe finds in the remux");
        assertEquals(hashes.get(0), EncryptedFixtures.ffmpegPacketHashes(MuxSupport.save("codec-id-copy-" + vector,
                remuxed), null, List.of()).get(0), "the packets ffmpeg reads from the remux");
    }

    @Test
    @DisplayName("identifies mkvmerge's A_REAL/LPCJ as RealAudio 1.0, and its USF subtitles")
    void mkvmerge() throws Exception {
        var real = read(bytes("smalt-mkvcodec-rv20-lpcj.mkv"));
        assertEquals(Codec.RA_144, real.tracks().get(1).codec());
        assertTrue(real.tracks().get(1).codecConfig().isPresent(), "the real_audio_v4_props_t of the CodecPrivate");
        var usf = read(bytes("smalt-mkvcodec-usf.mkv"));
        var track = assertInstanceOf(DataTrack.class, usf.tracks().getFirst());
        assertEquals(Codec.USF, track.codec());
        var config = new String(track.codecConfig().orElseThrow(), java.nio.charset.StandardCharsets.UTF_8);
        assertTrue(config.contains("Smalt USF sample"), config);
        var cues = usf.packets().get(track.id());
        assertEquals(2, cues.size());
        assertTrue(new String(cues.getFirst().data(), java.nio.charset.StandardCharsets.UTF_8).contains("First line"));
        assertEquals(1_000_000, track.timeBase().toMicros(cues.getFirst().pts()));
        assertEquals(1_500_000, track.timeBase().toMicros(cues.getFirst().duration()));
        var remuxed = read(MuxSupport.toMemory(usf.tracks(), cues, MatroskaMuxer::new));
        assertEquals(Codec.USF, remuxed.tracks().getFirst().codec());
        assertArrayEquals(track.codecConfig().orElseThrow(), remuxed.tracks().getFirst().codecConfig().orElseThrow());
    }

    /**
     * Returns a {@code TrackEntry} of a codec identifier, with one block.
     */
    private static EbmlWriter.Node entry(int number, String codecId) {
        var type = codecId.startsWith("V_") ? 1 : codecId.startsWith("A_") ? 2 : 17;
        var children = new ArrayList<EbmlWriter.Node>(List.of(uint(EbmlIds.TRACK_NUMBER, number),
                uint(EbmlIds.TRACK_UID, number), uint(EbmlIds.TRACK_TYPE, type), string(EbmlIds.CODEC_ID, codecId)));
        if (type == 1) {
            children.add(master(EbmlIds.VIDEO, uint(EbmlIds.PIXEL_WIDTH, 176), uint(EbmlIds.PIXEL_HEIGHT, 144)));
        } else if (type == 2) {
            children.add(master(EbmlIds.AUDIO, floating(EbmlIds.SAMPLING_FREQUENCY, 44100), uint(EbmlIds.CHANNELS, 2)));
        }
        return master(EbmlIds.TRACK_ENTRY, children);
    }

    @Test
    @DisplayName("identifies the other registry codecs as ffprobe names them")
    void registry() throws IOException, InterruptedException {
        var ids = List.of("V_REAL/RV30", "V_REAL/RV40", "A_REAL/28_8", "A_REAL/COOK", "A_REAL/SIPR", "A_REAL/ATRC",
                "A_REAL/RALF", "S_HDMV/TEXTST", "S_KATE", "S_IMAGE/BMP");
        var codecs = List.of(Codec.RV30, Codec.RV40, Codec.RA_288, Codec.COOK, Codec.SIPR, Codec.ATRAC3, Codec.RALF,
                Codec.HDMV_TEXT_SUBTITLE, Codec.KATE, Codec.BMP_SUBTITLE);
        var entries = new ArrayList<EbmlWriter.Node>();
        var blocks = new ArrayList<EbmlWriter.Node>(List.of(uint(EbmlIds.TIMESTAMP, 0)));
        for (var index = 0; index < ids.size(); index++) {
            entries.add(entry(index + 1, ids.get(index)));
            blocks.add(binary(EbmlIds.SIMPLE_BLOCK, block(index + 1, 0, 0x80, new byte[]{1, 2, 3, 4})));
        }
        var data = file("matroska", false, master(EbmlIds.INFO, uint(EbmlIds.TIMESTAMP_SCALE, 1_000_000)),
                master(EbmlIds.TRACKS, entries), master(EbmlIds.CLUSTER, blocks));
        var read = read(data);
        for (var index = 0; index < ids.size(); index++) {
            assertEquals(codecs.get(index), read.tracks().get(index).codec(), ids.get(index));
        }
        // ffmpeg names the streams of the codecs it knows (not RALF in Matroska, nor Kate and BMP subtitles); its
        // decoders reject the placeholder blocks, so the names come from its stream listing rather than ffprobe's
        Oracle.assume(Oracle.Tool.FFMPEG);
        var listing = Oracle.execute(Oracle.Tool.FFMPEG, Duration.ofMinutes(1), null, List.of("-hide_banner", "-i",
                MuxSupport.save("codec-ids-registry.mkv", data).toString())).stderr();
        var names = new HashMap<Integer, String>();
        var matcher = Pattern.compile("Stream #0:(\\d+)[^:]*: \\w+: (\\w+)").matcher(listing);
        while (matcher.find()) {
            names.put(Integer.parseInt(matcher.group(1)), matcher.group(2));
        }
        for (var index : List.of(0, 1, 2, 3, 4, 5, 7)) {
            assertEquals(codecs.get(index).displayName(), names.get(index), ids.get(index) + ": " + listing);
        }
    }
}
