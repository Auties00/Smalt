package com.github.auties00.smalt.container.hls;

import com.github.auties00.smalt.MediaLimits;
import com.github.auties00.smalt.container.DemuxerOptions;
import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.io.DataReferenceResolver;
import com.github.auties00.smalt.io.MediaSource;
import com.github.auties00.smalt.testkit.container.PresentationSamples;
import com.github.auties00.smalt.track.Packet;
import com.github.auties00.smalt.track.Track;
import com.github.auties00.smalt.track.TrackKind;
import java.io.IOException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Reads the tags of the revised HLS specification (draft-pantos-hls-rfc8216bis) and RFC 8216 that choose what a
 * presentation is read as: variables ({@code EXT-X-DEFINE}), session keys, the start ({@code EXT-X-START}), the
 * renditions of a language, date ranges, and the Low-Latency tags of media playlists ({@code EXT-X-PART},
 * {@code EXT-X-PRELOAD-HINT}, {@code EXT-X-SERVER-CONTROL}, {@code EXT-X-PART-INF}, {@code EXT-X-SKIP}). The
 * presentations are the packager's, rewritten to carry the tags: each must give the packets of the presentation
 * without them, or of the same presentation read from where the tags say.
 */
@DisplayName("HLS playlist tags")
class HlsTagsTest {
    private static List<String> lines(String text) throws MediaException.Malformed, MediaException.LimitExceeded {
        return HlsPlaylist.lines(text, MediaLimits.DEFAULT);
    }

    private static HlsPlaylist.MediaPlaylist media(String text) throws MediaException.Malformed,
            MediaException.LimitExceeded, MediaException.Unsupported.Feature {
        return HlsPlaylist.media(HlsPlaylist.define(lines(text), "", Map.of(), MediaLimits.DEFAULT).lines(), "", MediaLimits.DEFAULT);
    }

    /** A resolver of in-memory files that ignores the query of a location, and records every location asked. */
    private static final class Files implements DataReferenceResolver {
        private final Map<String, byte[]> files;
        private final List<String> requests = new ArrayList<>();

        Files(Map<String, byte[]> files) {
            this.files = files;
        }

        @Override
        public Optional<MediaSource> resolve(com.github.auties00.smalt.io.DataReference reference) {
            var location = reference.location();
            requests.add(location);
            var query = location.indexOf('?');
            return Optional.ofNullable(files.get(query < 0 ? location : location.substring(0, query)))
                    .map(MediaSource::of);
        }
    }

    private record Read(List<Track> tracks, List<Packet> packets) {
    }

    private static Read read(HlsDemuxer demuxer) throws IOException, MediaException, InterruptedException {
        try (demuxer) {
            var packets = new ArrayList<Packet>();
            for (var packet = demuxer.read(); packet != null; packet = demuxer.read()) {
                packets.add(packet);
            }
            return new Read(demuxer.tracks(), packets);
        }
    }

    private static Read read(String master, Map<String, byte[]> files, HlsDemuxerOptions options) throws IOException,
            MediaException, InterruptedException {
        return read(HlsDemuxer.open(master, DemuxerOptions.builder().dataReferences(new Files(files)).build(), options));
    }

    private static void assertSamePackets(Read expected, Read actual) {
        assertEquals(expected.tracks().size(), actual.tracks().size(), "tracks");
        assertEquals(expected.packets().size(), actual.packets().size(), "packets");
        for (var index = 0; index < expected.packets().size(); index++) {
            var want = expected.packets().get(index);
            var got = actual.packets().get(index);
            assertEquals(want.trackId(), got.trackId(), "packet " + index);
            assertEquals(want.pts(), got.pts(), "packet " + index);
            assertArrayEquals(want.data(), got.data(), "packet " + index);
        }
    }

    private static Map<String, byte[]> files(PresentationSamples.Sample sample) {
        var files = new HashMap<>(sample.others());
        files.put(sample.manifest(), sample.manifestBytes());
        return files;
    }

    private static String text(Map<String, byte[]> files, String name) {
        return new String(files.get(name), StandardCharsets.UTF_8);
    }

    private static void put(Map<String, byte[]> files, String name, String text) {
        files.put(name, text.getBytes(StandardCharsets.UTF_8));
    }

    @Nested
    @DisplayName("variables")
    class Variables {
        @Test
        @DisplayName("substitute in URI lines and in quoted-string and hexadecimal attribute values only")
        void substitution() throws MediaException.Malformed, MediaException.LimitExceeded,
                MediaException.Unsupported.Feature {
            var defined = HlsPlaylist.define(lines("""
                    #EXTM3U
                    #EXT-X-DEFINE:NAME="dir",VALUE="media"
                    #EXT-X-DEFINE:NAME="iv",VALUE="1F"
                    #EXT-X-TARGETDURATION:2
                    #EXT-X-KEY:METHOD=AES-128,URI="{$dir}/k.bin",IV=0x{$iv}
                    #EXTINF:2,a {$title} b
                    {$dir}/s.ts
                    """), "", Map.of(), MediaLimits.DEFAULT);
            assertEquals(Map.of("dir", "media", "iv", "1F"), defined.variables());
            var playlist = HlsPlaylist.media(defined.lines(), "", MediaLimits.DEFAULT);
            assertEquals("media/s.ts", playlist.segments().getFirst().uri());
            assertEquals("media/k.bin", playlist.segments().getFirst().key().uri());
            assertEquals(0x1F, playlist.segments().getFirst().key().iv()[15]);
            assertTrue(defined.lines().contains("#EXTINF:2,a {$title} b"), "the title of an EXTINF is not substituted");
        }

        @Test
        @DisplayName("import the variables of the master playlist and read query parameters of the playlist URI")
        void importAndQuery() throws MediaException.Malformed, MediaException.LimitExceeded,
                MediaException.Unsupported.Feature {
            var master = HlsPlaylist.define(lines("""
                    #EXTM3U
                    #EXT-X-DEFINE:NAME="cdn",VALUE="https://cdn.example"
                    #EXT-X-DEFINE:QUERYPARAM="token"
                    #EXT-X-STREAM-INF:BANDWIDTH=1
                    {$cdn}/v.m3u8?token={$token}
                    """), "https://origin.example/master.m3u8?a=1&token=x%2Fy", null, MediaLimits.DEFAULT);
            assertEquals("https://cdn.example/v.m3u8?token=x/y", HlsPlaylist.master(master.lines(), "",
                    master.variables()).variants().getFirst().uri());
            var media = HlsPlaylist.define(lines("""
                    #EXTM3U
                    #EXT-X-DEFINE:IMPORT="cdn"
                    #EXTINF:1,
                    {$cdn}/s.ts
                    """), "v.m3u8", master.variables(), MediaLimits.DEFAULT);
            assertEquals("https://cdn.example/s.ts", HlsPlaylist.media(media.lines(), "", MediaLimits.DEFAULT).segments().getFirst().uri());
        }

        @ParameterizedTest(name = "{0}")
        @ValueSource(strings = {"#EXTINF:1,\n{$missing}.ts", "#EXT-X-DEFINE:NAME=\"a\",VALUE=\"1\"\n"
                + "#EXT-X-DEFINE:NAME=\"a\",VALUE=\"2\"", "#EXT-X-DEFINE:IMPORT=\"cdn\"",
                "#EXT-X-DEFINE:QUERYPARAM=\"token\"", "#EXT-X-DEFINE:NAME=\"a\",IMPORT=\"b\"",
                "#EXT-X-DEFINE:NAME=\"a b\",VALUE=\"1\"", "#EXT-X-DEFINE:NAME=\"a\"",
                "#EXT-X-DEFINE:QUERYPARAM=\"t\"\n#EXTINF:1,\n{$t}.ts"})
        @DisplayName("reject undefined, repeated, unimportable and malformed variables")
        void malformed(String tags) {
            var text = "#EXTM3U\n" + tags + "\n";
            var uri = tags.contains("\"t\"") ? "v.m3u8?t=%2" : "v.m3u8";
            assertThrows(MediaException.Malformed.class, () -> HlsPlaylist.define(lines(text), uri, Map.of(), MediaLimits.DEFAULT));
        }

        @Test
        @DisplayName("read a presentation whose playlists name their files through variables, as the plain one")
        void presentation() throws IOException, MediaException, InterruptedException {
            var sample = PresentationSamples.of("hls-ts", Long.MAX_VALUE);
            var files = files(sample);
            var plain = read("master.m3u8", files, HlsDemuxerOptions.defaults());
            var master = text(files, "master.m3u8").replace("#EXT-X-INDEPENDENT-SEGMENTS",
                    "#EXT-X-INDEPENDENT-SEGMENTS\n#EXT-X-DEFINE:NAME=\"name\",VALUE=\"clip\"\n"
                            + "#EXT-X-DEFINE:QUERYPARAM=\"token\"").replace("\nclip.m3u8", "\n{$name}.m3u8?t={$token}");
            put(files, "master.m3u8", master);
            put(files, "clip.m3u8", text(files, "clip.m3u8").replace("#EXT-X-INDEPENDENT-SEGMENTS",
                    "#EXT-X-INDEPENDENT-SEGMENTS\n#EXT-X-DEFINE:IMPORT=\"name\"").replace("\nclip_", "\n{$name}_"));
            var resolver = new Files(files);
            var defined = read(HlsDemuxer.open("master.m3u8?token=abc", DemuxerOptions.builder()
                    .dataReferences(resolver).build(), HlsDemuxerOptions.defaults()));
            assertSamePackets(plain, defined);
            assertTrue(resolver.requests.contains("clip.m3u8?t=abc"), resolver.requests.toString());
        }
    }

    @Nested
    @DisplayName("master playlists")
    class Master {
        @Test
        @DisplayName("read the session keys before the media playlists, each key once")
        void sessionKeys() throws IOException, MediaException, InterruptedException {
            var sample = PresentationSamples.of("hls-aes", Long.MAX_VALUE);
            var files = files(sample);
            var plain = read("master.m3u8", files, HlsDemuxerOptions.defaults());
            put(files, "master.m3u8", text(files, "master.m3u8").replace("#EXT-X-INDEPENDENT-SEGMENTS",
                    "#EXT-X-INDEPENDENT-SEGMENTS\n#EXT-X-SESSION-KEY:METHOD=AES-128,URI=\"clip.key\"\n"
                            + "#EXT-X-SESSION-KEY:METHOD=SAMPLE-AES,URI=\"skd://fairplay\","
                            + "KEYFORMAT=\"com.apple.streamingkeydelivery\""));
            var resolver = new Files(files);
            var keyed = read(HlsDemuxer.open("master.m3u8", DemuxerOptions.builder().dataReferences(resolver).build(),
                    HlsDemuxerOptions.defaults()));
            assertSamePackets(plain, keyed);
            assertEquals(1, resolver.requests.stream().filter(request -> request.equals("clip.key")).count());
            assertTrue(resolver.requests.indexOf("clip.key") < resolver.requests.indexOf("clip.m3u8"),
                    resolver.requests.toString());
            assertFalse(resolver.requests.contains("skd://fairplay"), "a key of another key format is not read");
        }

        @Test
        @DisplayName("reject a session key of METHOD=NONE")
        void sessionKeyNone() {
            assertThrows(MediaException.Malformed.class, () -> HlsPlaylist.master(lines("""
                    #EXTM3U
                    #EXT-X-SESSION-KEY:METHOD=NONE
                    #EXT-X-STREAM-INF:BANDWIDTH=1
                    v.m3u8
                    """), "", Map.of()));
        }

        @Test
        @DisplayName("read one rendition of a group in the preferred language, or the default one")
        void languages() throws IOException, MediaException, InterruptedException {
            var sample = PresentationSamples.of("hls-cmaf", Long.MAX_VALUE);
            var files = files(sample);
            var master = text(files, "master.m3u8");
            var audio = master.lines().filter(line -> line.startsWith("#EXT-X-MEDIA:TYPE=AUDIO")).findFirst()
                    .orElseThrow();
            put(files, "master.m3u8", master.replace(audio, audio.replace("DEFAULT=YES", "DEFAULT=NO")
                    .replace("LANGUAGE=\"en\"", "LANGUAGE=\"fr-CA\"").replace("NAME=\"speech\"", "NAME=\"french\"")
                    .replace("speech_audio.m3u8", "french.m3u8") + "\n" + audio));
            files.put("french.m3u8", files.get("speech_audio.m3u8"));
            var all = read("master.m3u8", files, HlsDemuxerOptions.defaults());
            assertEquals(2, all.tracks().stream().filter(track -> track.kind() == TrackKind.AUDIO).count());
            for (var languages : List.of(List.of("de", "fr"), List.of("de"), List.of("EN"))) {
                try (var demuxer = HlsDemuxer.open("master.m3u8", DemuxerOptions.builder()
                        .dataReferences(new Files(files)).build(), HlsDemuxerOptions.builder()
                        .preferredLanguages(languages).build())) {
                    var audioTracks = demuxer.tracks().stream().filter(track -> track.kind() == TrackKind.AUDIO)
                            .toList();
                    assertEquals(1, audioTracks.size(), languages.toString());
                    // the rendition's NAME titles its tracks
                    var expected = languages.contains("fr") ? "french" : "speech";
                    assertEquals(expected, demuxer.trackMetadata(audioTracks.getFirst().id()).get("title"),
                            languages.toString());
                    assertEquals(1, demuxer.tracks().stream().filter(track -> track.kind() == TrackKind.DATA).count(),
                            "the subtitle group's only rendition");
                }
            }
        }

        @Test
        @DisplayName("fail when a variant selector returns no variant of the playlist")
        void foreignVariant() throws IOException, MediaException, InterruptedException {
            var sample = PresentationSamples.of("hls-ts", Long.MAX_VALUE);
            var files = files(sample);
            var options = HlsDemuxerOptions.builder().variantSelector(variants -> new HlsVariant("x.m3u8", 1,
                    java.util.OptionalLong.empty(), List.of(), java.util.OptionalInt.empty(),
                    java.util.OptionalInt.empty(), java.util.OptionalDouble.empty(), Optional.empty(), Optional.empty(),
                    Optional.empty(), Optional.empty(), Map.of())).build();
            assertThrows(IllegalStateException.class, () -> read("master.m3u8", files, options));
        }
    }

    @Nested
    @DisplayName("start")
    class Start {
        @ParameterizedTest(name = "TIME-OFFSET={0}, PRECISE={1}")
        @CsvSource({"0.9, NO", "0.9, YES", "-0.5, NO", "-0.5, YES", "100, NO", "-100, NO"})
        @DisplayName("seek to the start of the segment that holds the offset, or to the offset itself when precise")
        void start(double offset, String precise) throws IOException, MediaException, InterruptedException {
            var sample = PresentationSamples.of("hls-ts", Long.MAX_VALUE);
            var files = files(sample);
            var playlist = media(text(files, "clip.m3u8"));
            var length = playlist.endMicros();
            var micros = Math.round(offset * 1_000_000);
            var target = micros >= 0 ? Math.min(micros, length) : Math.max(length + micros, 0);
            if (precise.equals("NO")) {
                var segmentStart = 0L;
                for (var segment : playlist.segments()) {
                    if (segment.positionMicros() <= target) {
                        segmentStart = segment.positionMicros();
                    }
                }
                target = segmentStart;
            }
            // the reference: the presentation sought to that time after its first packet
            Read expected;
            try (var demuxer = HlsDemuxer.open("master.m3u8", DemuxerOptions.builder().dataReferences(new Files(files))
                    .build(), HlsDemuxerOptions.defaults())) {
                var first = demuxer.read();
                var track = demuxer.tracks().get(first.trackId() - 1);
                demuxer.seek(track.timeBase().toMicros(first.pts()) + target);
                var packets = new ArrayList<Packet>();
                for (var packet = demuxer.read(); packet != null; packet = demuxer.read()) {
                    packets.add(packet);
                }
                expected = new Read(demuxer.tracks(), packets);
            }
            put(files, "clip.m3u8", text(files, "clip.m3u8").replace("#EXT-X-INDEPENDENT-SEGMENTS",
                    "#EXT-X-INDEPENDENT-SEGMENTS\n#EXT-X-START:TIME-OFFSET=" + offset + ",PRECISE=" + precise));
            assertSamePackets(expected, read("master.m3u8", files, HlsDemuxerOptions.builder().honorStart(true)
                    .build()));
            var ignored = read("master.m3u8", files, HlsDemuxerOptions.defaults());
            assertSamePackets(read("master.m3u8", files(sample), HlsDemuxerOptions.defaults()), ignored);
        }

        @Test
        @DisplayName("parse a negative and a precise TIME-OFFSET, and reject a missing one")
        void parse() throws MediaException.Malformed, MediaException.LimitExceeded, MediaException.Unsupported.Feature {
            var playlist = media("#EXTM3U\n#EXT-X-START:TIME-OFFSET=-12.5,PRECISE=YES\n");
            assertEquals(new HlsPlaylist.Start(-12_500_000, true), playlist.start());
            assertThrows(MediaException.Malformed.class, () -> media("#EXTM3U\n#EXT-X-START:PRECISE=YES\n"));
        }
    }

    @Nested
    @DisplayName("Low-Latency tags")
    class LowLatency {
        @Test
        @DisplayName("parse parts, their byte ranges and gaps, the preload hint, the server control and the part target")
        void parts() throws MediaException.Malformed, MediaException.LimitExceeded, MediaException.Unsupported.Feature {
            var playlist = media("""
                    #EXTM3U
                    #EXT-X-TARGETDURATION:4
                    #EXT-X-PART-INF:PART-TARGET=1.004
                    #EXT-X-SERVER-CONTROL:CAN-BLOCK-RELOAD=YES,PART-HOLD-BACK=3.012,HOLD-BACK=12
                    #EXT-X-MEDIA-SEQUENCE:266
                    #EXT-X-MAP:URI="init.mp4"
                    #EXT-X-PROGRAM-DATE-TIME:2026-01-01T00:00:00Z
                    #EXT-X-PART:DURATION=1,URI="s266.mp4",BYTERANGE="100@0",INDEPENDENT=YES
                    #EXT-X-PART:DURATION=1,URI="s266.mp4",BYTERANGE="50"
                    #EXTINF:2,
                    s266.mp4
                    #EXT-X-PART:DURATION=1,URI="p267.0.mp4",INDEPENDENT=YES
                    #EXT-X-PART:DURATION=1,URI="p267.1.mp4",GAP=YES
                    #EXT-X-PART:DURATION=0.5,URI="p267.2.mp4"
                    #EXT-X-PRELOAD-HINT:TYPE=PART,URI="p267.3.mp4",BYTERANGE-START=10,BYTERANGE-LENGTH=20
                    #EXT-X-PRELOAD-HINT:TYPE=MAP,URI="next-init.mp4"
                    """);
            assertFalse(playlist.ended());
            assertEquals(4_000_000, playlist.targetMicros());
            assertEquals(1_004_000, playlist.partTargetMicros());
            assertEquals(new HlsPlaylist.ServerControl(true, 12_000_000, 3_012_000), playlist.control());
            assertEquals(267, playlist.nextSequence());
            assertEquals(4_500_000, playlist.endMicros());
            var parts = playlist.parts();
            assertEquals(4, parts.size(), "the gap part is left out");
            assertEquals(new HlsPlaylist.Segment("s266.mp4", 100, 50, 1_000_000, playlist.segments().getFirst()
                    .section(), null, 266, 0, 1_000_000, 1_767_225_601_000_000L), parts.get(1).segment(),
                    "a byte range without an offset continues the part before");
            assertEquals(1, parts.get(1).index());
            assertFalse(parts.get(1).independent());
            assertEquals(267, parts.get(2).segment().sequence());
            assertEquals(2_000_000, parts.get(2).parentPositionMicros());
            assertEquals(2, parts.get(3).index(), "the gap counts among the indexes");
            assertEquals(4_000_000, parts.get(3).segment().positionMicros());
            var hint = playlist.hint();
            assertEquals(3, hint.index());
            assertEquals(267, hint.segment().sequence());
            assertEquals(10, hint.segment().offset());
            assertEquals(20, hint.segment().length());
        }

        @Test
        @DisplayName("ignore a preload hint that a later part or segment overtakes")
        void staleHint() throws MediaException.Malformed, MediaException.LimitExceeded,
                MediaException.Unsupported.Feature {
            assertNull(media("""
                    #EXTM3U
                    #EXT-X-PRELOAD-HINT:TYPE=PART,URI="p0.mp4"
                    #EXT-X-PART:DURATION=1,URI="p0.mp4"
                    """).hint());
        }

        @Test
        @DisplayName("count the segments a delta update skips, and end a VOD playlist without EXT-X-ENDLIST")
        void skipAndType() throws MediaException.Malformed, MediaException.LimitExceeded,
                MediaException.Unsupported.Feature {
            var playlist = media("""
                    #EXTM3U
                    #EXT-X-PLAYLIST-TYPE:VOD
                    #EXT-X-MEDIA-SEQUENCE:10
                    #EXT-X-SKIP:SKIPPED-SEGMENTS=5
                    #EXTINF:1,
                    s15.ts
                    """);
            assertEquals(15, playlist.segments().getFirst().sequence());
            assertTrue(playlist.ended());
            assertThrows(MediaException.Malformed.class, () -> media("#EXTM3U\n#EXTINF:1,\na.ts\n"
                    + "#EXT-X-SKIP:SKIPPED-SEGMENTS=1\n"));
            assertThrows(MediaException.Malformed.class, () -> media("#EXTM3U\n#EXT-X-PART:URI=\"a\"\n"));
            assertThrows(MediaException.Malformed.class, () -> media("#EXTM3U\n#EXT-X-PART-INF:X=1\n"));
            assertThrows(MediaException.Malformed.class, () -> media("#EXTM3U\n#EXT-X-PRELOAD-HINT:URI=\"a\"\n"));
            assertThrows(MediaException.Malformed.class, () -> media(
                    "#EXTM3U\n#EXT-X-SERVER-CONTROL:HOLD-BACK=soon\n"));
        }

        @Test
        @DisplayName("refuse to follow a live media playlist read from a source, which cannot be reloaded")
        void sourceLive() throws IOException, MediaException, InterruptedException {
            var sample = PresentationSamples.of("hls-ts", Long.MAX_VALUE);
            var files = files(sample);
            var live = text(files, "clip.m3u8").replace("#EXT-X-ENDLIST\n", "").replace("#EXT-X-PLAYLIST-TYPE:VOD\n",
                    "");
            assertThrows(MediaException.Unsupported.class, () -> new HlsDemuxer(MediaSource.of(
                    live.getBytes(StandardCharsets.UTF_8)), DemuxerOptions.builder().dataReferences(new Files(files))
                    .build(), HlsDemuxerOptions.builder().followLive(true).build()));
        }
    }

    @Nested
    @DisplayName("date ranges")
    class DateRanges {
        @Test
        @DisplayName("place a date range on the playlist timeline by the dated segment before it")
        void positions() throws MediaException.Malformed, MediaException.LimitExceeded,
                MediaException.Unsupported.Feature {
            var playlist = media("""
                    #EXTM3U
                    #EXT-X-DATERANGE:ID="a",START-DATE="2026-01-01T00:00:03Z"
                    #EXT-X-DATERANGE:ID="b",START-DATE="2025-12-31T23:59:59Z"
                    #EXT-X-DATERANGE:START-DATE="2026-01-01T00:00:00Z"
                    #EXTINF:2,
                    s0.ts
                    #EXT-X-PROGRAM-DATE-TIME:2026-01-01T00:00:00Z
                    #EXTINF:2,
                    s1.ts
                    #EXT-X-DISCONTINUITY
                    #EXT-X-PROGRAM-DATE-TIME:2026-01-01T00:00:02.5Z
                    #EXTINF:2,
                    s2.ts
                    """);
            var ranges = playlist.dateRanges();
            assertEquals(2, ranges.size(), "a range without an ID is left out");
            assertEquals(4_500_000, ranges.get(0).positionMicros(), "after the dated segment that starts before it");
            assertEquals(1_000_000, ranges.get(1).positionMicros(), "before the first dated segment");
        }

        @Test
        @DisplayName("merge the ranges of one ID across the playlists of a presentation")
        void merged() throws IOException, MediaException, InterruptedException {
            var sample = PresentationSamples.of("hls-cmaf", Long.MAX_VALUE);
            var files = files(sample);
            var range = "#EXT-X-PROGRAM-DATE-TIME:2026-01-01T00:00:00Z\n#EXT-X-DATERANGE:ID=\"ad\",START-DATE="
                    + "\"2026-01-01T00:00:01Z\",DURATION=0.5";
            put(files, "clip_video.m3u8", text(files, "clip_video.m3u8").replace("#EXT-X-MAP", range
                    + ",X-COM-EXAMPLE=\"video\"\n#EXT-X-MAP"));
            put(files, "speech_audio.m3u8", text(files, "speech_audio.m3u8").replace("#EXT-X-MAP", range
                    + ",SCTE35-CMD=0xABC\n#EXT-X-MAP"));
            try (var demuxer = HlsDemuxer.open("master.m3u8", DemuxerOptions.builder()
                    .dataReferences(new Files(files)).build(), HlsDemuxerOptions.defaults())) {
                var ranges = demuxer.dateRanges();
                assertEquals(1, ranges.size());
                var ad = ranges.getFirst();
                assertEquals(Instant.parse("2026-01-01T00:00:01Z"), ad.startDate());
                assertEquals(Optional.of(Instant.parse("2026-01-01T00:00:01.5Z")), ad.endDate(), "the DURATION");
                assertEquals(Map.of("X-COM-EXAMPLE", "video"), ad.clientAttributes());
                assertArrayEquals(new byte[]{0x0A, (byte) 0xBC}, ad.scte35Command().orElseThrow());
                assertEquals(java.util.OptionalLong.of(1_000_000), ad.timeMicros());
                assertFalse(ad.endsOnNext());
            }
        }
    }
}
