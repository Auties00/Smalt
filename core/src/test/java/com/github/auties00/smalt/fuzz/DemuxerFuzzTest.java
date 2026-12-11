package com.github.auties00.smalt.fuzz;

import com.code_intelligence.jazzer.junit.FuzzTest;
import com.github.auties00.smalt.container.ContainerFormat;
import com.github.auties00.smalt.container.DecryptionKeys;
import com.github.auties00.smalt.container.ts.TsDemuxer;
import com.github.auties00.smalt.container.ts.TsDemuxerOptions;
import com.github.auties00.smalt.io.MediaSource;
import com.github.auties00.smalt.testkit.fuzz.Fuzz;
import com.github.auties00.smalt.testkit.fuzz.FuzzMedia;
import com.github.auties00.smalt.testkit.fuzz.FuzzPresentations;

import java.util.HexFormat;

/**
 * Fuzz targets of the demuxers, one per container format that Smalt reads. Each input is detected, demuxed to
 * the last packet, seeked, probed and, where the format carries tags, tag-edited (see {@link FuzzMedia#demuxer}).
 */
class DemuxerFuzzTest {
    // the key of the encrypted seeds, for every key identifier
    private static final DecryptionKeys ENCRYPTED = DecryptionKeys.single(HexFormat.of()
            .parseHex("ebdd62f16814d27b68ef122afce4ae3c"));

    // the content key of the encrypted MXF seeds (SMPTE ST 429-6), for every key identifier
    private static final DecryptionKeys MXF_ENCRYPTED = DecryptionKeys.single(HexFormat.of()
            .parseHex("00112233445566778899aabbccddeeff"));

    @FuzzTest
    void mp4(byte[] data) throws Exception {
        FuzzMedia.demuxer(ContainerFormat.MP4, data);
    }

    @FuzzTest
    void matroska(byte[] data) throws Exception {
        FuzzMedia.demuxer(ContainerFormat.MATROSKA, data);
    }

    @FuzzTest
    void matroskaLinked(byte[] data) throws Exception {
        FuzzMedia.linkedMatroska(data);
    }

    @FuzzTest
    void mp4Encrypted(byte[] data) throws Exception {
        FuzzMedia.demuxer(ContainerFormat.MP4, data, ENCRYPTED);
    }

    @FuzzTest
    void matroskaEncrypted(byte[] data) throws Exception {
        FuzzMedia.demuxer(ContainerFormat.MATROSKA, data, ENCRYPTED);
    }

    @FuzzTest
    void ogg(byte[] data) throws Exception {
        FuzzMedia.demuxer(ContainerFormat.OGG, data);
    }

    @FuzzTest
    void oggStream(byte[] data) throws Exception {
        FuzzMedia.streamDemuxer(ContainerFormat.OGG, data);
    }

    @FuzzTest
    void mpegAudio(byte[] data) throws Exception {
        FuzzMedia.demuxer(ContainerFormat.MPEG_AUDIO, data);
    }

    @FuzzTest
    void adts(byte[] data) throws Exception {
        FuzzMedia.demuxer(ContainerFormat.ADTS, data);
    }

    @FuzzTest
    void wav(byte[] data) throws Exception {
        FuzzMedia.demuxer(ContainerFormat.WAV, data);
    }

    @FuzzTest
    void flac(byte[] data) throws Exception {
        FuzzMedia.demuxer(ContainerFormat.FLAC, data);
    }

    @FuzzTest
    void amr(byte[] data) throws Exception {
        FuzzMedia.demuxer(ContainerFormat.AMR, data);
    }

    @FuzzTest
    void aiff(byte[] data) throws Exception {
        FuzzMedia.demuxer(ContainerFormat.AIFF, data);
    }

    @FuzzTest
    void caf(byte[] data) throws Exception {
        FuzzMedia.demuxer(ContainerFormat.CAF, data);
    }

    @FuzzTest
    void mpegTs(byte[] data) throws Exception {
        FuzzMedia.demuxer(ContainerFormat.MPEG_TS, data);
    }

    /**
     * Demuxes a transport stream with every program exposed: each track must belong to one exposed program and each
     * packet to a track, before and after a seek to the start.
     */
    @FuzzTest
    void mpegTsAllPrograms(byte[] data) throws Exception {
        var run = Fuzz.start("mpeg-ts-all-programs");
        var options = TsDemuxerOptions.builder().limits(Fuzz.LIMITS).allPrograms().build();
        run.step("demux", () -> {
            try (var demuxer = new TsDemuxer(MediaSource.of(data), options)) {
                var ids = new java.util.HashSet<Integer>();
                for (var track : demuxer.tracks()) {
                    if (!ids.add(track.id())) {
                        throw new AssertionError("two tracks of identifier " + track.id());
                    }
                    var program = demuxer.programOf(track.id())
                            .orElseThrow(() -> new AssertionError("track " + track.id() + " has no program"));
                    if (!demuxer.exposedPrograms().contains(program)) {
                        throw new AssertionError("track " + track.id() + " of unexposed program " + program);
                    }
                    demuxer.trackDisposition(track.id());
                }
                for (var pass = 0; pass < 2; pass++) {
                    for (var count = 0; count < Fuzz.MAX_PACKETS; count++) {
                        var packet = demuxer.read();
                        if (packet == null) {
                            break;
                        }
                        if (!ids.contains(packet.trackId())) {
                            throw new AssertionError("a packet of unknown track " + packet.trackId());
                        }
                        run.output();
                    }
                    if (!demuxer.isSeekable()) {
                        break;
                    }
                    demuxer.seek(0);
                }
            }
        });
    }

    @FuzzTest
    void subRip(byte[] data) throws Exception {
        FuzzMedia.demuxer(ContainerFormat.SUBRIP, data);
    }

    @FuzzTest
    void webVtt(byte[] data) throws Exception {
        FuzzMedia.demuxer(ContainerFormat.WEBVTT, data);
    }

    @FuzzTest
    void hls(byte[] data) throws Exception {
        FuzzPresentations.demuxer(ContainerFormat.HLS, data);
    }

    @FuzzTest
    void dash(byte[] data) throws Exception {
        FuzzPresentations.demuxer(ContainerFormat.DASH, data);
    }

    @FuzzTest
    void hlsLive(byte[] data) throws Exception {
        FuzzPresentations.liveHls(data);
    }

    @FuzzTest
    void dashLive(byte[] data) throws Exception {
        FuzzPresentations.liveDash(data);
    }
}
