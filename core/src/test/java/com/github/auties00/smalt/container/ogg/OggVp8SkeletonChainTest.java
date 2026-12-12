package com.github.auties00.smalt.container.ogg;

import com.github.auties00.smalt.audio.ChannelLayout;
import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.io.MediaSink;
import com.github.auties00.smalt.io.MediaSource;
import com.github.auties00.smalt.testkit.Fixtures;
import com.github.auties00.smalt.testkit.Oracle;
import com.github.auties00.smalt.testkit.Packets;
import com.github.auties00.smalt.track.AudioTrack;
import com.github.auties00.smalt.track.Codec;
import com.github.auties00.smalt.track.DataTrack;
import com.github.auties00.smalt.track.Packet;
import com.github.auties00.smalt.track.Rational;
import com.github.auties00.smalt.track.Track;
import com.github.auties00.smalt.track.VideoTrack;
import java.io.IOException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Covers the Ogg muxer's VP8 streams (the Xiph Ogg VP8 mapping as FFmpeg writes it), its Ogg Skeleton 4.0 streams
 * and its chained links (RFC 3533 section 4): FFmpeg's VP8 Ogg remuxed and compared with ffprobe's packets and
 * FFmpeg's own headers and granule positions, Skeleton page order and fields, chained files that Smalt and FFmpeg
 * read back link by link, and the misuse the muxer rejects.
 */
@DisplayName("Ogg VP8, Skeleton and chained output")
class OggVp8SkeletonChainTest {
    @TempDir
    Path directory;

    record Probed(int stream, long pts, long crc, boolean key) {
    }

    /** Returns ffprobe's packets of a file in file order. */
    static List<Probed> probe(Path file) throws IOException {
        Oracle.assume(Oracle.Tool.FFPROBE);
        var output = new String(Oracle.run(Oracle.Tool.FFPROBE, Duration.ofMinutes(2), List.of("-v", "error",
                "-show_entries", "packet=stream_index,pts,flags,data_hash", "-show_data_hash", "CRC32", "-of",
                "compact=p=0:nk=0", file.toString())), StandardCharsets.UTF_8);
        var packets = new ArrayList<Probed>();
        for (var line : output.split("\\R")) {
            if (line.isBlank()) {
                continue;
            }
            var fields = new HashMap<String, String>();
            for (var field : line.split("\\|")) {
                var equals = field.indexOf('=');
                fields.put(field.substring(0, equals), field.substring(equals + 1));
            }
            var hash = fields.get("data_hash");
            packets.add(new Probed(Integer.parseInt(fields.get("stream_index")), Long.parseLong(fields.get("pts")),
                    Long.parseLong(hash.substring(hash.indexOf(':') + 1), 16), fields.get("flags").startsWith("K")));
        }
        return packets;
    }

    Path write(byte[] data, String name) throws Exception {
        var file = directory.resolve(name);
        Files.write(file, data);
        return file;
    }

    record Demuxed(List<Track> tracks, List<Packet> packets) {
        List<Packet> of(Track track) {
            return packets.stream().filter(packet -> packet.trackId() == track.id()).toList();
        }
    }

    static Demuxed demux(byte[] file) throws IOException, MediaException, InterruptedException {
        try (var demuxer = new OggDemuxer(MediaSource.of(file))) {
            var packets = Packets.readAll(demuxer);
            return new Demuxed(demuxer.tracks(), packets);
        }
    }

    static long le64(byte[] data, int offset) {
        var value = 0L;
        for (var index = 7; index >= 0; index--) {
            value = value << 8 | (data[offset + index] & 0xFF);
        }
        return value;
    }

    @Nested
    @DisplayName("VP8")
    class Vp8 {
        Path ffmpegVp8() throws IOException {
            Oracle.assumeEncoder("libvpx");
            return Fixtures.ffmpeg("ogg", List.of("-f", "lavfi", "-i", "testsrc=size=96x64:rate=15:duration=3"),
                    List.of("-c:v", "libvpx", "-g", "10", "-b:v", "150k", "-auto-alt-ref", "0"));
        }

        byte[] remux(byte[] source, OggMuxerOptions options) throws IOException, MediaException.Malformed,
                MediaException, MediaException.Unsupported, MediaException.LimitExceeded, InterruptedException {
            var demuxed = demux(source);
            var sink = MediaSink.memory();
            try (var muxer = new OggMuxer(sink, options)) {
                muxer.addTrack(demuxed.tracks().getFirst());
                for (var packet : demuxed.packets()) {
                    muxer.writePacket(packet);
                }
                muxer.finish();
            }
            return sink.toByteArray();
        }

        @Test
        @DisplayName("remuxes FFmpeg's VP8 Ogg into the same stream header, packets, times and key frames, which"
                + " FFmpeg decodes")
        void remuxesFfmpeg() throws Exception {
            var source = ffmpegVp8();
            var original = Fixtures.read(source);
            var written = remux(original, OggMuxerOptions.builder().serial(1).build());
            var file = write(written, "vp8.ogg");
            assertArrayEquals(OggMuxerTest.pages(original).getFirst().body(),
                    OggMuxerTest.pages(written).getFirst().body(), "the OVP80 stream information header");
            var theirs = demux(original);
            var ours = demux(written);
            var track = assertInstanceOf(VideoTrack.class, ours.tracks().getFirst());
            assertEquals(Codec.VP8, track.codec());
            assertEquals(96, track.width());
            assertEquals(64, track.height());
            assertEquals(new Rational(15, 1), track.frameRate().orElseThrow());
            assertEquals(theirs.packets().size(), ours.packets().size());
            for (var index = 0; index < ours.packets().size(); index++) {
                var a = theirs.packets().get(index);
                var b = ours.packets().get(index);
                assertArrayEquals(a.data(), b.data(), "packet " + index);
                assertEquals(a.pts(), b.pts(), "pts " + index);
                assertEquals(a.keyframe(), b.keyframe(), "key " + index);
            }
            var expected = probe(source);
            var actual = probe(file);
            assertEquals(expected, actual, "ffprobe's packets");
            Oracle.assertDecodesCleanly(file);
        }

        @Test
        @DisplayName("writes the granule positions FFmpeg writes for a page that ends on the same frame")
        void granules() throws IOException, MediaException.Malformed, MediaException, InterruptedException {
            var source = Fixtures.read(ffmpegVp8());
            var written = remux(source, OggMuxerOptions.builder().serial(1).maxPacketsPerPage(1).build());
            var expected = new HashMap<Long, Long>();
            for (var page : OggMuxerTest.pages(source)) {
                if (page.packetsCompleted() > 0 && page.granule() > 0) {
                    expected.put(page.granule() >>> 32, page.granule());
                }
            }
            var compared = 0;
            var frames = 0L;
            for (var page : OggMuxerTest.pages(written).subList(2, OggMuxerTest.pages(written).size())) {
                frames++;
                assertEquals(frames, page.granule() >>> 32, "frames shown up to the end of the page's frame");
                assertEquals(3, (page.granule() >>> 30) & 3);
                if (expected.containsKey(frames)) {
                    assertEquals(expected.get(frames), page.granule(), "granule of frame " + frames);
                    compared++;
                }
            }
            assertTrue(compared >= 4, "pages of FFmpeg's file end on frames of ours");
        }

        @Test
        @DisplayName("counts frames that are not shown as taking no time")
        void hiddenFrames() throws IOException, MediaException.Malformed, MediaException.Unsupported,
                MediaException.LimitExceeded, MediaException, InterruptedException {
            var track = VideoTrack.builder().id(1).codec(Codec.VP8).timeBase(new Rational(1, 30)).width(32)
                    .height(16).frameRate(new Rational(30, 1)).build();
            var sink = MediaSink.memory();
            try (var muxer = new OggMuxer(sink, OggMuxerOptions.builder().serial(5).maxPacketsPerPage(1).build())) {
                muxer.addTrack(track);
                muxer.writePacket(new Packet(1, new byte[]{0x10, 0, 0, (byte) 0x9D, 0x01, 0x2A}, 0, 0, 1, true));
                muxer.writePacket(new Packet(1, new byte[]{0x01, 0, 0, 7}, 1, 1, 0, false));
                muxer.writePacket(new Packet(1, new byte[]{0x11, 0, 0, 8}, 1, 1, 1, false));
                muxer.finish();
            }
            var pages = OggMuxerTest.pages(sink.toByteArray());
            assertEquals(5, pages.size());
            assertEquals(1L << 32 | 3L << 30, pages.get(2).granule());
            assertEquals(1L << 32 | 3L << 30 | 1L << 3, pages.get(3).granule());
            assertEquals(2L << 32 | 3L << 30 | 1L << 3, pages.get(4).granule());
            assertEquals(OggPageReader.FLAG_EOS, pages.get(4).flags() & OggPageReader.FLAG_EOS);
            var comment = pages.get(1).body();
            assertEquals("OVP80", new String(comment, 0, 5, StandardCharsets.US_ASCII));
            assertEquals(2, comment[5]);
            assertEquals(0x20, comment[6]);
            var read = demux(sink.toByteArray()).packets();
            assertEquals(List.of(0L, 1L, 1L), read.stream().map(Packet::pts).toList());
        }

        @Test
        @DisplayName("rejects a VP8 track without frame rate or size and a stream that does not start with a key"
                + " frame")
        void rejects() throws MediaException.Malformed, MediaException.Unsupported {
            var muxer = new OggMuxer(MediaSink.memory());
            var base = VideoTrack.builder().id(1).codec(Codec.VP8).timeBase(new Rational(1, 30)).width(32).height(16);
            assertThrows(IllegalArgumentException.class, () -> muxer.addTrack(base.build()), "no frame rate");
            assertThrows(IllegalArgumentException.class,
                    () -> muxer.addTrack(base.frameRate(new Rational(30, 1)).width(70000).build()), "too wide");
            muxer.addTrack(base.frameRate(new Rational(30, 1)).width(32).build());
            assertThrows(IllegalArgumentException.class,
                    () -> muxer.writePacket(new Packet(1, new byte[]{0x11, 0, 0, 1}, 0, 0, 1, false)));
            assertThrows(IllegalArgumentException.class,
                    () -> muxer.writePacket(new Packet(1, new byte[]{0x10, 0}, 0, 0, 1, true)), "truncated");
        }
    }

    static AudioTrack opus(Path tone) throws IOException, MediaException, InterruptedException {
        return (AudioTrack) demux(Fixtures.read(tone)).tracks().getFirst();
    }

    @Nested
    @DisplayName("Skeleton")
    class Skeleton {
        static void mux(MediaSink sink, List<Demuxed> inputs) throws IOException, MediaException.Malformed,
                MediaException.Unsupported, MediaException.LimitExceeded, MediaException.CapacityExceeded,
                InterruptedException {
            try (var muxer = new OggMuxer(sink, OggMuxerOptions.builder().serial(100).skeleton(true).build())) {
                for (var demuxed : inputs) {
                    muxer.addTrack(demuxed.tracks().getFirst());
                }
                for (var demuxed : inputs) {
                    for (var packet : demuxed.packets()) {
                        muxer.writePacket(packet);
                    }
                }
                muxer.finish();
            }
        }

        @Test
        @DisplayName("opens the link with a fishead, describes each stream in a fisbone before any data page and"
                + " records the link length and content offset on a seekable sink")
        void layout() throws Exception {
            var opusFile = Fixtures.tone("opus", 440, 48000, 2, 1.5, List.of("-c:a", "libopus"));
            var vorbisFile = Fixtures.tone("ogg", 660, 44100, 1, 1.5, List.of("-c:a", "libvorbis"));
            var opus = demux(Fixtures.read(opusFile));
            var vorbis = demux(Fixtures.read(vorbisFile));
            var vorbisTrack = ((AudioTrack) vorbis.tracks().getFirst()).toBuilder().id(2).language("ita").build();
            var vorbisPackets = vorbis.packets().stream().map(packet -> packet.withTrackId(2)).toList();
            var inputs = List.of(opus, new Demuxed(List.of(vorbisTrack), vorbisPackets));
            var seekable = MediaSink.memory();
            mux(seekable, inputs);
            var file = seekable.toByteArray();
            var streamed = new ByteArrayOutputStream();
            mux(MediaSink.of(streamed), inputs);

            var pages = OggMuxerTest.pages(file);
            var skeleton = pages.getFirst();
            assertEquals(OggPageReader.FLAG_BOS, skeleton.flags());
            assertEquals(102, skeleton.serial(), "after the serial numbers of the tracks");
            var fishead = skeleton.body();
            assertEquals(80, fishead.length);
            assertEquals("fishead\0", new String(fishead, 0, 8, StandardCharsets.US_ASCII));
            assertEquals(4, fishead[8]);
            assertEquals(0, fishead[10]);
            assertEquals(1000, le64(fishead, 20));
            assertEquals(1000, le64(fishead, 36));
            assertEquals(file.length, le64(fishead, 64), "segment length");
            var offset = 0L;
            var contentPage = -1;
            for (var index = 0; index < pages.size(); index++) {
                var page = pages.get(index);
                if (page.serial() == 102 && (page.flags() & OggPageReader.FLAG_EOS) != 0) {
                    assertEquals(0, page.body().length);
                    assertArrayEquals(new int[]{0}, page.lacing());
                    contentPage = index + 1;
                    offset += 27 + page.lacing().length;
                    break;
                }
                offset += 27 + page.lacing().length + page.body().length;
            }
            assertEquals(offset, le64(fishead, 72), "content byte offset");
            assertEquals(OggPageReader.FLAG_BOS, pages.get(1).flags());
            assertEquals(OggPageReader.FLAG_BOS, pages.get(2).flags());
            var fisbones = pages.subList(3, contentPage).stream().filter(page -> page.serial() == 102
                    && page.body().length > 0).toList();
            assertEquals(2, fisbones.size());
            for (var page : pages.subList(0, contentPage)) {
                assertEquals(0, page.granule(), "header pages have granule position 0");
            }
            var bone = fisbones.get(0).body();
            assertEquals("fisbone\0", new String(bone, 0, 8, StandardCharsets.US_ASCII));
            assertEquals(44, OggMuxerTest.le32(bone, 8));
            assertEquals(100, OggMuxerTest.le32(bone, 12));
            assertEquals(2, OggMuxerTest.le32(bone, 16));
            assertEquals(48000, le64(bone, 20));
            assertEquals(1, le64(bone, 28));
            assertEquals(4, OggMuxerTest.le32(bone, 44));
            assertEquals("Content-Type: audio/opus\r\nRole: audio/main\r\nName: audio_" + opus.tracks().getFirst().id()
                    + "\r\n", new String(bone, 52, bone.length - 52, StandardCharsets.UTF_8));
            var vorbisBone = fisbones.get(1).body();
            assertEquals(101, OggMuxerTest.le32(vorbisBone, 12));
            assertEquals(3, OggMuxerTest.le32(vorbisBone, 16));
            assertEquals(44100, le64(vorbisBone, 20));
            assertEquals(2, OggMuxerTest.le32(vorbisBone, 44));
            assertEquals("Content-Type: audio/vorbis\r\nRole: audio/alternate\r\nName: audio_2\r\nLanguage: ita\r\n",
                    new String(vorbisBone, 52, vorbisBone.length - 52, StandardCharsets.UTF_8));

            var stream = streamed.toByteArray();
            assertEquals(file.length, stream.length);
            var streamedHead = OggMuxerTest.pages(stream).getFirst().body();
            assertEquals(0, le64(streamedHead, 64), "no segment length on a stream");
            assertEquals(0, le64(streamedHead, 72), "no content offset on a stream");

            var read = demux(file);
            var skeletonTrack = read.tracks().stream().filter(track -> track instanceof DataTrack).findFirst()
                    .orElseThrow();
            assertEquals("skeleton", ((DataTrack) skeletonTrack).handler().orElseThrow());
            var readOpus = read.tracks().stream().filter(track -> track.codec() == Codec.OPUS).findFirst()
                    .orElseThrow();
            assertEquals(opus.packets().size(), read.of(readOpus).size());
            var written = write(file, "skeleton.ogg");
            var expected = probe(opusFile).stream().map(Probed::crc).toList();
            var streams = byStream(probe(written));
            var actual = streams.values().stream().filter(packets -> packets.getFirst().crc() == expected.getFirst())
                    .findFirst().orElseThrow().stream().map(Probed::crc).toList();
            assertEquals(expected, actual, "ffprobe's packets of the Opus stream");
            Oracle.assertDecodesCleanly(written);
        }
    }

    @Nested
    @DisplayName("chained links")
    class Chained {
        /**
         * Chains an Opus link and a second link, with and without Skeleton streams. FFmpeg 8.0.3 reads chained links
         * only while they keep their codec and channel count ("failed to create or replace stream" and "Channel change
         * is not supported" otherwise, for FFmpeg's own files concatenated too) and in files of one stream per link
         * ("Changing stream parameters in multistream ogg is not implemented"), so it checks the stereo Opus to stereo
         * Opus chain without Skeleton, and Smalt alone the others.
         */
        @ParameterizedTest(name = "second link of {0}")
        @ValueSource(strings = {"opus", "vorbis"})
        @DisplayName("ends each link before the next one starts, and the links read back through Smalt and FFmpeg")
        void links(String secondCodec) throws Exception {
            var firstFile = Fixtures.tone("opus", 440, 48000, 2, 1.0, List.of("-c:a", "libopus"));
            var first = demux(Fixtures.read(firstFile));
            var secondFile = secondCodec.equals("opus")
                    ? Fixtures.tone("opus", 660, 48000, 2, 1.2, List.of("-c:a", "libopus"))
                    : Fixtures.tone("ogg", 880, 44100, 1, 1.2, List.of("-c:a", "libvorbis"));
            var second = demux(Fixtures.read(secondFile));
            var secondTrack = second.tracks().getFirst();
            var renumbered = ((AudioTrack) secondTrack).toBuilder().id(secondTrack.id() + 10).build();
            for (var skeleton : new boolean[]{false, true}) {
                var sink = MediaSink.memory();
                try (var muxer = new OggMuxer(sink, OggMuxerOptions.builder().serial(7).skeleton(skeleton).build())) {
                    muxer.addTrack(first.tracks().getFirst());
                    for (var packet : first.packets()) {
                        muxer.writePacket(packet);
                    }
                    muxer.startLink();
                    assertThrows(IllegalArgumentException.class, () -> muxer.addTrack(first.tracks().getFirst()),
                            "an identifier of an ended link");
                    assertThrows(IllegalArgumentException.class, () -> muxer.writePacket(first.packets().getFirst()),
                            "a packet of an ended link");
                    muxer.addTrack(renumbered);
                    for (var packet : second.packets()) {
                        muxer.writePacket(packet.withTrackId(renumbered.id()));
                    }
                    muxer.finish();
                }
                var file = sink.toByteArray();
                var pages = OggMuxerTest.pages(file);
                var ended = new java.util.HashSet<Integer>();
                var serials = new java.util.LinkedHashSet<Integer>();
                for (var page : pages) {
                    serials.add(page.serial());
                    if ((page.flags() & OggPageReader.FLAG_BOS) != 0 && page.serial() >= (skeleton ? 9 : 8)) {
                        assertEquals(skeleton ? 2 : 1, ended.size(), "the first link has ended");
                    }
                    if ((page.flags() & OggPageReader.FLAG_EOS) != 0) {
                        ended.add(page.serial());
                    }
                }
                assertEquals(skeleton ? List.of(8, 7, 10, 9) : List.of(7, 8), List.copyOf(serials));
                if (skeleton) {
                    var firstLinkLength = 0L;
                    for (var page : pages) {
                        if (page.serial() == 10) {
                            break;
                        }
                        firstLinkLength += 27 + page.lacing().length + page.body().length;
                    }
                    assertEquals(firstLinkLength, le64(pages.getFirst().body(), 64), "first segment length");
                }
                var read = demux(file);
                var audio = read.tracks().stream().filter(track -> track instanceof AudioTrack).toList();
                assertEquals(List.of(Codec.OPUS, secondCodec.equals("opus") ? Codec.OPUS : Codec.VORBIS),
                        audio.stream().map(Track::codec).toList());
                assertEquals(first.packets().stream().map(packet -> Arrays.hashCode(packet.data())).toList(),
                        read.of(audio.get(0)).stream().map(packet -> Arrays.hashCode(packet.data())).toList());
                assertEquals(second.packets().stream().map(packet -> Arrays.hashCode(packet.data())).toList(),
                        read.of(audio.get(1)).stream().map(packet -> Arrays.hashCode(packet.data())).toList());
                if (secondCodec.equals("opus") && !skeleton) {
                    var written = write(file, "chained" + skeleton + ".ogg");
                    var expected = new ArrayList<Long>();
                    for (var source : List.of(firstFile, secondFile)) {
                        probe(source).forEach(packet -> expected.add(packet.crc()));
                    }
                    var actual = probe(written).stream().map(Probed::crc).filter(expected::contains).toList();
                    assertEquals(expected, actual, "ffprobe's packets of both links");
                    Oracle.assertDecodesCleanly(written);
                }
            }
        }

        @Test
        @DisplayName("rejects a link without tracks and keeps finish from writing an empty one")
        void misuse() throws IOException, MediaException.Malformed, MediaException.CapacityExceeded, MediaException,
                MediaException.Unsupported, MediaException.LimitExceeded, InterruptedException {
            var source = demux(Fixtures.read(Fixtures.tone("opus", 440, 48000, 1, 0.2, List.of("-c:a", "libopus"))));
            var sink = MediaSink.memory();
            var muxer = new OggMuxer(sink, OggMuxerOptions.builder().serial(3).build());
            assertThrows(IllegalStateException.class, muxer::startLink);
            muxer.addTrack(source.tracks().getFirst());
            muxer.startLink();
            assertThrows(IllegalStateException.class, muxer::startLink, "the new link has no track");
            muxer.finish();
            var pages = OggMuxerTest.pages(sink.toByteArray());
            assertEquals(OggPageReader.FLAG_EOS, pages.getLast().flags() & OggPageReader.FLAG_EOS);
            assertTrue(pages.stream().allMatch(page -> page.serial() == 3), "a single link of one stream");
            assertThrows(IllegalStateException.class, muxer::startLink);
        }

        @Test
        @DisplayName("rewrites the STREAMINFO of a FLAC stream of an ended link")
        void flacOfEndedLink() throws IOException, MediaException.Malformed, MediaException.CapacityExceeded,
                MediaException, MediaException.Unsupported, MediaException.LimitExceeded, InterruptedException {
            var flacFile = Fixtures.tone("flac", 500, 44100, 1, 0.5, List.of());
            var flac = demux(Fixtures.read(Fixtures.ffmpeg("oga", List.of("-i", flacFile.toString()),
                    List.of("-c:a", "copy"))));
            var track = flac.tracks().getFirst();
            var config = track.codecConfig().orElseThrow().clone();
            var sink = MediaSink.memory();
            try (var muxer = new OggMuxer(sink, OggMuxerOptions.builder().serial(1).build())) {
                muxer.addTrack(track);
                for (var packet : flac.packets()) {
                    muxer.writePacket(packet);
                }
                muxer.startLink();
                muxer.addTrack(AudioTrack.builder().id(track.id() + 1).codec(Codec.OPUS)
                        .timeBase(Rational.timeBaseOf(48000)).sampleRate(48000).layout(ChannelLayout.MONO).build());
                config[8 + 4] ^= 0x01;
                muxer.updateCodecConfig(track.id(), config);
                muxer.finish();
            }
            var head = OggMuxerTest.pages(sink.toByteArray()).getFirst().body();
            assertEquals(config[8 + 4], head[13 + 4 + 4], "the minimum frame size of the rewritten STREAMINFO");
        }
    }

    static Map<Integer, List<Probed>> byStream(List<Probed> packets) {
        var streams = new HashMap<Integer, List<Probed>>();
        for (var packet : packets) {
            streams.computeIfAbsent(packet.stream(), _ -> new ArrayList<>()).add(packet);
        }
        return streams;
    }
}
