package com.github.auties00.smalt.container.hls;

import com.github.auties00.smalt.MediaLimits;
import com.github.auties00.smalt.container.Containers;
import com.github.auties00.smalt.container.DemuxerOptions;
import com.github.auties00.smalt.container.packaging.PackageOutput;
import com.github.auties00.smalt.container.packaging.Packager;
import com.github.auties00.smalt.container.packaging.PackagingOptions;
import com.github.auties00.smalt.container.packaging.Rendition;
import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.io.DataReference;
import com.github.auties00.smalt.io.DataReferenceResolver;
import com.github.auties00.smalt.io.MediaSink;
import com.github.auties00.smalt.io.MediaSource;
import com.github.auties00.smalt.testkit.container.PresentationSamples;
import com.github.auties00.smalt.testkit.io.InterruptedFiles;
import com.github.auties00.smalt.testkit.io.InterruptedReaders;
import com.github.auties00.smalt.track.Packet;
import com.github.auties00.smalt.track.Track;
import java.io.IOException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.IntFunction;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Follows live HLS playlists (RFC 8216 clause 6.3.4, rfc8216bis clause 6.3.7). The playlists are those the packager
 * writes while it packages a clip as a live presentation, every version recorded and served in turn by a resolver that
 * plays the server, or Low-Latency playlists built from the packager's fragmented MP4 segments, each pair of segments a
 * segment and its two segments its partial segments. The reference is the same presentation read once it has ended:
 * following the playlist from a segment must give the packets of the ended playlist from that segment, and the
 * reloads must keep to the waits the RFC sets.
 */
@DisplayName("HLS live playlists")
class HlsLiveTest {
    private static final Path CLIP = Path.of("src", "test", "resources", "samples", "mp4", "faststart.mp4");

    /** How many times the clip is played over. */
    private static final int LOOPS = 5;

    private static final Pattern SEQUENCE = Pattern.compile("_HLS_msn=(\\d+)(?:&_HLS_part=(\\d+))?");

    /**
     * A packaged presentation: its files, and every version of each playlist in the order the packager wrote them.
     */
    private record Recording(Map<String, byte[]> files, Map<String, List<String>> versions) {
        /** {@return the media playlists, every playlist but the master playlist} */
        List<String> mediaPlaylists() {
            return versions.keySet().stream().filter(name -> !name.equals("master.m3u8")).toList();
        }
    }

    /**
     * Packages the clip played five times over, about ten seconds, in half-second segments, recording every file and
     * playlist version.
     */
    private static Recording record(PackagingOptions options) throws IOException, MediaException, InterruptedException {
        var files = new LinkedHashMap<String, byte[]>();
        var versions = new LinkedHashMap<String, List<String>>();
        PackageOutput output = name -> new MediaSink() {
            private final ByteArrayOutputStream bytes = new ByteArrayOutputStream();

            @Override
            public long position() {
                return bytes.size();
            }

            @Override
            public void position(long position) {
                throw new UnsupportedOperationException();
            }

            @Override
            public boolean isSeekable() {
                return false;
            }

            @Override
            public void write(ByteBuffer data) {
                var copy = new byte[data.remaining()];
                data.get(copy);
                bytes.writeBytes(copy);
            }

            @Override
            public void close() {
                files.put(name, bytes.toByteArray());
                if (name.endsWith(".m3u8")) {
                    versions.computeIfAbsent(name, key -> new ArrayList<>())
                            .add(bytes.toString(StandardCharsets.UTF_8));
                }
            }
        };
        try (var source = MediaSource.of(CLIP); var demuxer = Containers.openDemuxer(source)) {
            var tracks = demuxer.tracks();
            var clip = new ArrayList<Packet>();
            var first = new HashMap<Integer, Packet>();
            var last = new HashMap<Integer, Long>();
            for (var packet = demuxer.read(); packet != null; packet = demuxer.read()) {
                clip.add(packet);
                first.putIfAbsent(packet.trackId(), packet);
                last.put(packet.trackId(), packet.dts());
            }
            // each loop of a track follows its last packet of the loop before by one frame (the clip's last audio
            // frame is shorter), so that its timestamps run on
            var looped = new ArrayList<Packet>();
            for (var loop = 0; loop < LOOPS; loop++) {
                for (var packet : clip) {
                    var head = first.get(packet.trackId());
                    var shift = loop * (last.get(packet.trackId()) - head.dts() + head.duration());
                    looped.add(new Packet(packet.trackId(), packet.data(), packet.pts() + shift, packet.dts() + shift,
                            packet.duration(), packet.flags(), packet.sideData()));
                }
            }
            looped.sort(java.util.Comparator.comparingLong(packet -> tracks.get(packet.trackId() - 1).timeBase()
                    .toMicros(packet.dts())));
            try (var writer = Packager.open(List.of(Rendition.builder(tracks).name("clip").build()), output,
                    options.toBuilder().segmentMicros(500_000).build())) {
                for (var packet : looped) {
                    writer.writePacket("clip", packet);
                }
                writer.finish();
            }
        }
        return new Recording(files, versions);
    }

    /**
     * A live server over a recording: a request of a media playlist returns its next version (the first one served
     * being {@code first}), or for a blocking request ({@code _HLS_msn}) the first version that holds what it asks
     * for; the last version is returned from then on. Every other file is returned as it is.
     */
    private static final class Server implements DataReferenceResolver {
        private final Map<String, byte[]> files;
        private final Map<String, List<String>> versions;
        private final Map<String, Integer> served = new HashMap<>();
        private final List<String> requests = new ArrayList<>();
        private final int first;
        private final int step;

        Server(Map<String, byte[]> files, Map<String, List<String>> versions, int first, int step) {
            this.files = files;
            this.versions = versions;
            this.first = first;
            this.step = step;
        }

        @Override
        public Optional<MediaSource> resolve(DataReference reference) {
            var location = reference.location();
            requests.add(location);
            var query = location.indexOf('?');
            var name = query < 0 ? location : location.substring(0, query);
            var list = versions.get(name);
            if (list != null && list.size() > 1) {
                var matcher = SEQUENCE.matcher(location);
                int index;
                if (matcher.find()) {
                    var sequence = Long.parseLong(matcher.group(1));
                    var part = matcher.group(2) == null ? -1 : Integer.parseInt(matcher.group(2));
                    index = list.size() - 1;
                    for (var candidate = 0; candidate < list.size(); candidate++) {
                        if (holds(list.get(candidate), sequence, part)) {
                            index = candidate;
                            break;
                        }
                    }
                } else {
                    var count = served.merge(name, 1, Integer::sum) - 1;
                    index = Math.min(first + count * step, list.size() - 1);
                }
                return Optional.of(MediaSource.of(list.get(index).getBytes(StandardCharsets.UTF_8)));
            }
            return Optional.ofNullable(files.get(name)).map(MediaSource::of);
        }

        /** Returns the requests of a file, in order. */
        List<String> requests(String name) {
            return requests.stream().filter(location -> location.equals(name) || location.startsWith(name + "?"))
                    .toList();
        }

        /** Returns whether a playlist version holds a segment, or a part of it. */
        private static boolean holds(String playlist, long sequence, int part) {
            HlsPlaylist.MediaPlaylist parsed;
            try {
                parsed = HlsPlaylist.media(HlsPlaylist.lines(playlist, MediaLimits.DEFAULT), "", MediaLimits.DEFAULT);
            } catch (MediaException exception) {
                throw new AssertionError("the test's playlists parse", exception);
            }
            if (parsed.ended()) {
                return true;
            }
            for (var segment : parsed.segments()) {
                if (segment.sequence() >= sequence) {
                    return true;
                }
            }
            for (var candidate : parsed.parts()) {
                if (candidate.segment().sequence() > sequence || candidate.segment().sequence() == sequence
                        && candidate.index() >= part) {
                    return true;
                }
            }
            return false;
        }
    }

    /** A sleeper that records how long it was asked to wait, and waits for none of it. */
    private static final class Waits implements HlsDemuxerOptions.Sleeper {
        private final List<Duration> waits = new ArrayList<>();

        @Override
        public void sleep(Duration duration) {
            waits.add(duration);
        }
    }

    /** A demuxer read to the end, with its tracks. */
    private record Read(List<Track> tracks, List<Packet> packets, List<HlsDateRange> dateRanges) {
        List<Packet> of(int trackId) {
            return packets.stream().filter(packet -> packet.trackId() == trackId).toList();
        }
    }

    private static Read read(HlsDemuxer demuxer) throws IOException, MediaException, InterruptedException {
        try (demuxer) {
            var packets = new ArrayList<Packet>();
            for (var packet = demuxer.read(); packet != null; packet = demuxer.read()) {
                packets.add(packet);
            }
            return new Read(demuxer.tracks(), packets, demuxer.dateRanges());
        }
    }

    private static Read follow(Server server, String playlist, HlsDemuxerOptions options) throws IOException,
            MediaException, InterruptedException {
        return read(HlsDemuxer.open(playlist, DemuxerOptions.builder().dataReferences(server).build(), options));
    }

    private static Read ended(Map<String, byte[]> files, String playlist) throws IOException, MediaException,
            InterruptedException {
        DataReferenceResolver resolver = reference -> Optional.ofNullable(files.get(reference.location()))
                .map(MediaSource::of);
        return read(new HlsDemuxer(MediaSource.of(files.get(playlist)), DemuxerOptions.builder()
                .dataReferences(resolver).build()));
    }

    /** Asserts that two reads have the same tracks and the same packets, timestamps included. */
    private static void assertSamePackets(Read expected, Read actual) {
        assertEquals(expected.tracks().size(), actual.tracks().size(), "tracks");
        for (var index = 0; index < expected.tracks().size(); index++) {
            assertEquals(expected.tracks().get(index).codec(), actual.tracks().get(index).codec(), "track " + index);
        }
        assertEquals(expected.packets().size(), actual.packets().size(), "packets");
        for (var index = 0; index < expected.packets().size(); index++) {
            var want = expected.packets().get(index);
            var got = actual.packets().get(index);
            assertEquals(want.trackId(), got.trackId(), "packet " + index + " track");
            assertEquals(want.pts(), got.pts(), "packet " + index + " pts");
            assertEquals(want.dts(), got.dts(), "packet " + index + " dts");
            assertEquals(want.flags(), got.flags(), "packet " + index + " flags");
            assertArrayEquals(want.data(), got.data(), "packet " + index + " data");
        }
    }

    /** Returns a playlist version that lists the segments from a media sequence number on and ends. */
    private static String endedFrom(List<String> versions, long first) {
        // every segment any version lists, by media sequence number
        var segments = new java.util.TreeMap<Long, List<String>>();
        String header = null;
        for (var version : versions) {
            var lines = version.lines().toList();
            var sequence = 0L;
            var pending = new ArrayList<String>();
            var head = new StringBuilder();
            var inHeader = true;
            for (var line : lines) {
                if (line.startsWith("#EXT-X-MEDIA-SEQUENCE:")) {
                    sequence = Long.parseLong(line.substring("#EXT-X-MEDIA-SEQUENCE:".length()));
                    continue;
                }
                if (line.startsWith("#EXTINF") || line.startsWith("#EXT-X-PROGRAM-DATE-TIME")
                        || line.startsWith("#EXT-X-DISCONTINUITY") && !line.startsWith("#EXT-X-DISCONTINUITY-")) {
                    inHeader = false;
                    pending.add(line);
                } else if (!line.isBlank() && !line.startsWith("#")) {
                    pending.add(line);
                    segments.putIfAbsent(sequence, List.copyOf(pending));
                    pending.clear();
                    sequence++;
                } else if (inHeader && !line.startsWith("#EXT-X-ENDLIST") && !line.startsWith("#EXT-X-PLAYLIST-TYPE")) {
                    head.append(line).append('\n');
                }
            }
            header = header == null ? head.toString() : header;
        }
        var text = new StringBuilder(header).append("#EXT-X-MEDIA-SEQUENCE:").append(first).append('\n');
        for (var entry : segments.tailMap(first).values()) {
            for (var line : entry) {
                text.append(line).append('\n');
            }
        }
        return text.append("#EXT-X-ENDLIST\n").toString();
    }

    private static HlsDemuxerOptions.Builder live(Waits waits) {
        return HlsDemuxerOptions.builder().followLive(true).sleeper(waits);
    }

    @Nested
    @DisplayName("packaged live presentations")
    class Packaged {
        private static Recording live(PackagingOptions options) throws IOException, MediaException,
                InterruptedException {
            return record(options.toBuilder().presentation(PackagingOptions.Presentation.LIVE).build());
        }

        @ParameterizedTest(name = "{0}")
        @ValueSource(strings = {"ts", "cmaf"})
        @DisplayName("give the packets of the ended playlist when followed from its first segment, waiting a target "
                + "duration between reloads that change it")
        void fromFirstSegment(String layout) throws IOException, MediaException, InterruptedException {
            var options = (layout.equals("ts") ? PackagingOptions.hls() : PackagingOptions.hlsCmaf()).toBuilder()
                    .windowSegments(1000).build();
            var recording = live(options);
            var playlists = recording.mediaPlaylists();
            assertFalse(playlists.isEmpty());
            var server = new Server(recording.files(), recording.versions(), 0, 1);
            var waits = new Waits();
            var demuxer = HlsDemuxer.open("master.m3u8", DemuxerOptions.builder().dataReferences(server).build(),
                    HlsLiveTest.live(waits).liveFromFirstSegment(true).build());
            assertEquals(-1, demuxer.durationMicros());
            assertFalse(demuxer.isSeekable());
            assertThrows(UnsupportedOperationException.class, () -> demuxer.seek(0));
            var followed = read(demuxer);
            // the last version of each playlist ends and lists every segment
            var files = new HashMap<>(recording.files());
            assertSamePackets(ended(files, "master.m3u8"), followed);
            var target = HlsPlaylist.media(HlsPlaylist.lines(recording.versions().get(playlists.getFirst())
                    .getLast(), MediaLimits.DEFAULT), "", MediaLimits.DEFAULT).targetMicros();
            assertFalse(waits.waits.isEmpty());
            for (var wait : waits.waits) {
                assertEquals(Duration.ofNanos(target * 1000), wait, "each reload found the playlist changed");
            }
            for (var playlist : playlists) {
                assertEquals(recording.versions().get(playlist).size(), server.requests(playlist).size(),
                        playlist + ": one request per version");
            }
        }

        @Test
        @DisplayName("start three target durations before the end of a sliding window and read on as it slides")
        void slidingWindow() throws IOException, MediaException, InterruptedException {
            var recording = live(PackagingOptions.hls().toBuilder().windowSegments(3).build());
            var playlist = recording.mediaPlaylists().getFirst();
            var versions = recording.versions().get(playlist);
            var first = versions.size() / 2;
            var server = new Server(recording.files(), recording.versions(), first, 1);
            var followed = follow(server, playlist, HlsLiveTest.live(new Waits()).build());
            // RFC 8216 clause 6.3.3: the last segment that starts at least three target durations before the end
            var start = HlsPlaylist.media(HlsPlaylist.lines(versions.get(first), MediaLimits.DEFAULT), "", MediaLimits.DEFAULT);
            var end = start.endMicros();
            var chosen = start.segments().getFirst();
            for (var segment : start.segments()) {
                if (segment.positionMicros() <= end - 3 * start.targetMicros()) {
                    chosen = segment;
                }
            }
            var files = new HashMap<>(recording.files());
            files.put("expected.m3u8", endedFrom(versions, chosen.sequence()).getBytes(StandardCharsets.UTF_8));
            assertSamePackets(ended(files, "expected.m3u8"), followed);
        }

        @Test
        @DisplayName("skip the segments that left the window between two reloads")
        void fallingBehind() throws IOException, MediaException, InterruptedException {
            var recording = live(PackagingOptions.hls().toBuilder().windowSegments(3).build());
            var playlist = recording.mediaPlaylists().getFirst();
            var versions = recording.versions().get(playlist);
            // each reload sees the playlist eight versions on: eight segments added, past the window of three target
            // durations
            var server = new Server(recording.files(), recording.versions(), 0, 8);
            var followed = follow(server, playlist, HlsLiveTest.live(new Waits()).liveFromFirstSegment(true).build());
            var read = new ArrayList<Long>();
            for (var index = 0; index < versions.size(); index += 8) {
                for (var segment : HlsPlaylist.media(HlsPlaylist.lines(versions.get(index), MediaLimits.DEFAULT), "", MediaLimits.DEFAULT).segments()) {
                    if (read.isEmpty() || segment.sequence() > read.getLast()) {
                        read.add(segment.sequence());
                    }
                }
            }
            var last = HlsPlaylist.media(HlsPlaylist.lines(versions.getLast(), MediaLimits.DEFAULT), "", MediaLimits.DEFAULT).segments();
            for (var segment : last) {
                if (segment.sequence() > read.getLast()) {
                    read.add(segment.sequence());
                }
            }
            assertTrue(read.size() < last.getLast().sequence() + 1, "some segments left the window unread: " + read);
            // the packets of each run of consecutive segments read are those of the ended playlist of that run
            var files = new HashMap<>(recording.files());
            var expected = new ArrayList<Packet>();
            var runStart = 0;
            for (var index = 1; index <= read.size(); index++) {
                if (index == read.size() || read.get(index) != read.get(index - 1) + 1) {
                    var text = endedFrom(versions, read.get(runStart));
                    var kept = new StringBuilder();
                    var count = 0L;
                    for (var line : text.lines().toList()) {
                        if (line.equals("#EXT-X-ENDLIST")) {
                            continue;
                        }
                        if (!line.startsWith("#") && !line.isBlank()) {
                            count++;
                        }
                        if (count > index - runStart) {
                            break;
                        }
                        kept.append(line).append('\n');
                    }
                    files.put("run.m3u8", kept.append("#EXT-X-ENDLIST\n").toString()
                            .getBytes(StandardCharsets.UTF_8));
                    var run = ended(files, "run.m3u8");
                    for (var packet : run.packets()) {
                        expected.add(packet);
                    }
                    runStart = index;
                }
            }
            assertEquals(expected.size(), followed.packets().size(), "packets");
            for (var index = 0; index < expected.size(); index++) {
                assertArrayEquals(expected.get(index).data(), followed.packets().get(index).data(), "packet " + index);
            }
        }

        @Test
        @DisplayName("end a playlist that stops changing after six target durations of half-target waits")
        void stall() throws IOException, MediaException, InterruptedException {
            var recording = live(PackagingOptions.hls().toBuilder().windowSegments(3).build());
            var playlist = recording.mediaPlaylists().getFirst();
            var frozen = recording.versions().get(playlist).get(4);
            var server = new Server(recording.files(), Map.of(playlist, List.of(frozen, frozen)), 0, 0);
            var waits = new Waits();
            var followed = follow(server, playlist, HlsLiveTest.live(waits).liveFromFirstSegment(true).build());
            var parsed = HlsPlaylist.media(HlsPlaylist.lines(frozen, MediaLimits.DEFAULT), "", MediaLimits.DEFAULT);
            var files = new HashMap<>(recording.files());
            files.put("frozen.m3u8", (frozen + "#EXT-X-ENDLIST\n").getBytes(StandardCharsets.UTF_8));
            assertSamePackets(ended(files, "frozen.m3u8"), followed);
            var target = Duration.ofNanos(parsed.targetMicros() * 1000);
            var expected = new ArrayList<Duration>();
            expected.add(target);
            for (var index = 0; index < 12; index++) {
                expected.add(target.dividedBy(2));
            }
            assertEquals(expected, waits.waits);
            var shorter = new Waits();
            follow(new Server(recording.files(), Map.of(playlist, List.of(frozen, frozen)), 0, 0), playlist,
                    HlsLiveTest.live(shorter).liveStallTimeout(target).build());
            assertEquals(List.of(target, target.dividedBy(2), target.dividedBy(2)), shorter.waits);
        }

        @Test
        @DisplayName("reload at once with delivery directives when the server can block, never waiting")
        void blockingReload() throws IOException, MediaException, InterruptedException {
            var recording = live(PackagingOptions.hls().toBuilder().windowSegments(1000).build());
            var playlist = recording.mediaPlaylists().getFirst();
            var blocking = new HashMap<String, List<String>>();
            blocking.put(playlist, recording.versions().get(playlist).stream()
                    .map(text -> text.replace("#EXT-X-TARGETDURATION", "#EXT-X-SERVER-CONTROL:CAN-BLOCK-RELOAD=YES\n"
                            + "#EXT-X-TARGETDURATION")).toList());
            var server = new Server(recording.files(), blocking, 0, 1);
            var waits = new Waits();
            var followed = follow(server, playlist, HlsLiveTest.live(waits).liveFromFirstSegment(true).build());
            assertEquals(List.of(), waits.waits);
            var requests = server.requests(playlist);
            for (var index = 1; index < requests.size(); index++) {
                assertEquals(playlist + "?_HLS_msn=" + index, requests.get(index), "request " + index);
            }
            var files = new HashMap<>(recording.files());
            files.put(playlist, blocking.get(playlist).getLast().getBytes(StandardCharsets.UTF_8));
            assertSamePackets(ended(files, playlist), followed);
        }

        @Test
        @DisplayName("start at the segment that holds an honored EXT-X-START offset from the end")
        void start() throws IOException, MediaException, InterruptedException {
            var recording = live(PackagingOptions.hls().toBuilder().windowSegments(1000).build());
            var playlist = recording.mediaPlaylists().getFirst();
            var versions = recording.versions().get(playlist).stream()
                    .map(text -> text.replace("#EXT-X-TARGETDURATION", "#EXT-X-START:TIME-OFFSET=-1.2\n"
                            + "#EXT-X-TARGETDURATION")).toList();
            var first = versions.size() / 2;
            var server = new Server(recording.files(), Map.of(playlist, versions), first, 1);
            var followed = follow(server, playlist, HlsLiveTest.live(new Waits()).honorStart(true).build());
            var start = HlsPlaylist.media(HlsPlaylist.lines(versions.get(first), MediaLimits.DEFAULT), "", MediaLimits.DEFAULT);
            var target = start.endMicros() - 1_200_000;
            var chosen = start.segments().getFirst();
            for (var segment : start.segments()) {
                if (segment.positionMicros() <= target) {
                    chosen = segment;
                }
            }
            var files = new HashMap<>(recording.files());
            files.put("expected.m3u8", endedFrom(versions, chosen.sequence()).getBytes(StandardCharsets.UTF_8));
            assertSamePackets(ended(files, "expected.m3u8"), followed);
        }

        @Test
        @DisplayName("merge the date ranges of every reload, timed by the program date of the first segment read")
        void dateRanges() throws IOException, MediaException, InterruptedException {
            var date = Instant.parse("2026-01-01T00:00:00Z");
            var recording = live(PackagingOptions.hls().toBuilder().windowSegments(1000).programDateTime(date)
                    .build());
            var playlist = recording.mediaPlaylists().getFirst();
            var versions = new ArrayList<String>();
            var original = recording.versions().get(playlist);
            for (var index = 0; index < original.size(); index++) {
                var tags = new StringBuilder("#EXT-X-DATERANGE:ID=\"break\",CLASS=\"ads\",START-DATE=\""
                        + "2026-01-01T00:00:01.000Z\",PLANNED-DURATION=1.5,SCTE35-OUT=0xFC302000\n");
                if (index >= 2) {
                    tags.append("#EXT-X-DATERANGE:ID=\"break\",END-DATE=\"2026-01-01T00:00:02.250Z\","
                            + "SCTE35-IN=0xFC302001\n");
                    tags.append("#EXT-X-DATERANGE:ID=\"chapter-1\",CLASS=\"chapters\",START-DATE=\""
                            + "2026-01-01T00:00:00.500Z\",END-ON-NEXT=YES,X-TITLE=\"one\"\n");
                    tags.append("#EXT-X-DATERANGE:ID=\"chapter-2\",CLASS=\"chapters\",START-DATE=\""
                            + "2026-01-01T00:00:01.750+00:00\",END-ON-NEXT=YES\n");
                }
                // a range without a start date only informs
                tags.append("#EXT-X-DATERANGE:ID=\"undated\",CLASS=\"x\"\n");
                var text = original.get(index);
                var at = text.indexOf("#EXT-X-PROGRAM-DATE-TIME");
                versions.add(text.substring(0, at) + tags + text.substring(at));
            }
            var server = new Server(recording.files(), Map.of(playlist, versions), 0, 1);
            var followed = follow(server, playlist, HlsLiveTest.live(new Waits()).liveFromFirstSegment(true).build());
            var ranges = followed.dateRanges();
            assertEquals(List.of("chapter-1", "break", "chapter-2"), ranges.stream().map(HlsDateRange::id).toList());
            var chapter = ranges.getFirst();
            assertEquals(Optional.of("chapters"), chapter.rangeClass());
            assertEquals(Optional.of(Instant.parse("2026-01-01T00:00:01.750Z")), chapter.endDate(), "END-ON-NEXT");
            assertEquals(Map.of("X-TITLE", "one"), chapter.clientAttributes());
            assertEquals(java.util.OptionalLong.of(500_000), chapter.timeMicros());
            var adBreak = ranges.get(1);
            assertEquals(Instant.parse("2026-01-01T00:00:01Z"), adBreak.startDate());
            assertEquals(Optional.of(Instant.parse("2026-01-01T00:00:02.250Z")), adBreak.endDate());
            assertEquals(Optional.of(Duration.ofMillis(1500)), adBreak.plannedDuration());
            assertArrayEquals(new byte[]{(byte) 0xFC, 0x30, 0x20, 0x00}, adBreak.scte35Out().orElseThrow());
            assertArrayEquals(new byte[]{(byte) 0xFC, 0x30, 0x20, 0x01}, adBreak.scte35In().orElseThrow());
            assertEquals(java.util.OptionalLong.of(1_000_000), adBreak.timeMicros());
            assertEquals(Optional.empty(), ranges.get(2).endDate(), "the last of its class has no next");
        }
    }

    @Nested
    @DisplayName("discontinuities")
    class Discontinuities {
        @ParameterizedTest(name = "{0}, from the {1} version")
        @CsvSource({"hls-discontinuity, discontinuity", "hls-discontinuity, first", "hls-cmaf-discontinuity, first"})
        @DisplayName("place the sections after a discontinuity that reloads add as the ended playlist does, leaving out "
                + "a track of a codec the first segments read do not have")
        void discontinuity(String name, String from) throws IOException, MediaException, InterruptedException {
            var sample = PresentationSamples.of(name, Long.MAX_VALUE);
            var full = new String(sample.manifestBytes(), StandardCharsets.UTF_8);
            // one version per segment: the playlist up to that segment, live
            var versions = new ArrayList<String>();
            var text = new StringBuilder();
            var first = -1;
            var discontinuity = false;
            for (var line : full.lines().toList()) {
                if (line.equals("#EXT-X-ENDLIST") || line.startsWith("#EXT-X-PLAYLIST-TYPE")) {
                    continue;
                }
                discontinuity |= line.equals("#EXT-X-DISCONTINUITY");
                text.append(line).append('\n');
                if (!line.isBlank() && !line.startsWith("#")) {
                    if (discontinuity && first < 0) {
                        first = versions.size();
                    }
                    versions.add(text.toString());
                }
            }
            versions.add(full);
            assertTrue(first > 0, "the playlist has a discontinuity");
            var server = new Server(sample.others(), Map.of(sample.manifest(), versions),
                    from.equals("first") ? 0 : first, 1);
            var followed = follow(server, sample.manifest(), HlsLiveTest.live(new Waits()).liveFromFirstSegment(true)
                    .build());
            var files = new HashMap<>(sample.others());
            files.put(sample.manifest(), sample.manifestBytes());
            var expected = ended(files, sample.manifest());
            // a track first seen after the discontinuity is left out when the first versions read do not have it
            var kept = expected.tracks().stream().filter(track -> followed.tracks().stream()
                    .anyMatch(candidate -> candidate.codec() == track.codec())).toList();
            assertEquals(followed.tracks().size(), kept.size());
            if (name.equals("hls-discontinuity") && from.equals("first")) {
                assertEquals(expected.tracks().size() - 1, kept.size(), "the HEVC track of the second section");
            } else {
                assertEquals(expected.tracks().size(), kept.size());
            }
            for (var track : kept) {
                var want = expected.of(track.id());
                var got = followed.of(track.id());
                assertEquals(want.size(), got.size(), "track " + track.id());
                for (var index = 0; index < want.size(); index++) {
                    assertArrayEquals(want.get(index).data(), got.get(index).data(), "track " + track.id() + " packet "
                            + index);
                    assertEquals(want.get(index).pts(), got.get(index).pts(), "track " + track.id() + " packet "
                            + index + " pts");
                }
            }
        }
    }

    @Nested
    @DisplayName("renditions")
    class Renditions {
        /** Returns one version of a media playlist per segment, live, then the ended playlist. */
        private static List<String> progressive(String full) {
            var versions = new ArrayList<String>();
            var text = new StringBuilder();
            for (var line : full.lines().toList()) {
                if (line.equals("#EXT-X-ENDLIST") || line.startsWith("#EXT-X-PLAYLIST-TYPE")) {
                    continue;
                }
                text.append(line).append('\n');
                if (!line.isBlank() && !line.startsWith("#")) {
                    versions.add(text.toString());
                }
            }
            versions.add(full);
            return versions;
        }

        @Test
        @DisplayName("follow a variant and its WebVTT subtitles, each cue read once")
        void subtitles() throws IOException, MediaException, InterruptedException {
            var sample = PresentationSamples.of("hls-ts", Long.MAX_VALUE);
            var files = new HashMap<>(sample.others());
            files.put(sample.manifest(), sample.manifestBytes());
            var versions = new HashMap<String, List<String>>();
            for (var playlist : List.of("clip.m3u8", "cues.m3u8")) {
                versions.put(playlist, progressive(new String(files.get(playlist), StandardCharsets.UTF_8)));
            }
            var server = new Server(files, versions, 0, 1);
            var followed = follow(server, sample.manifest(), HlsLiveTest.live(new Waits()).liveFromFirstSegment(true)
                    .build());
            var expected = ended(files, sample.manifest());
            assertEquals(expected.tracks().size(), followed.tracks().size());
            for (var track : expected.tracks()) {
                var want = expected.of(track.id());
                var got = followed.of(track.id());
                assertEquals(want.size(), got.size(), "track " + track.id() + " " + track.codec());
                for (var index = 0; index < want.size(); index++) {
                    assertArrayEquals(want.get(index).data(), got.get(index).data(), "track " + track.id() + " packet "
                            + index);
                    assertEquals(want.get(index).pts(), got.get(index).pts(), "track " + track.id() + " packet "
                            + index + " pts");
                }
            }
        }

        @ParameterizedTest(name = "{0}")
        @ValueSource(strings = {"ts", "cmaf"})
        @DisplayName("go on after an interrupt of any request, read or wait as if there had been none")
        void retried(String layout) throws Exception {
            var recording = Packaged.live((layout.equals("ts") ? PackagingOptions.hls() : PackagingOptions.hlsCmaf())
                    .toBuilder().windowSegments(1000).build());
            var interrupts = new InterruptedFiles();
            var server = interrupts.of(new Server(recording.files(), recording.versions(), 0, 1));
            try (var plain = HlsDemuxer.open("master.m3u8", DemuxerOptions.builder().dataReferences(
                         new Server(recording.files(), recording.versions(), 0, 1)).build(),
                         HlsLiveTest.live(new Waits()).liveFromFirstSegment(true).build());
                 var demuxer = HlsDemuxer.open("master.m3u8", DemuxerOptions.builder().dataReferences(server).build(),
                         HlsDemuxerOptions.builder().followLive(true).liveFromFirstSegment(true)
                                 .sleeper(_ -> interrupts.point()).build())) {
                InterruptedReaders.assertRetries(plain, demuxer, interrupts, 0);
                assertEquals(plain.dateRanges(), demuxer.dateRanges());
            }
        }

        @Test
        @DisplayName("propagate the InterruptedException of the wait for a reload")
        void interrupted() throws IOException, MediaException, InterruptedException {
            var recording = record(PackagingOptions.hls().toBuilder().presentation(PackagingOptions.Presentation.LIVE)
                    .windowSegments(1000).build());
            var playlist = recording.mediaPlaylists().getFirst();
            var server = new Server(recording.files(), recording.versions(), 0, 1);
            var interrupt = new InterruptedException();
            HlsDemuxerOptions.Sleeper interrupting = duration -> {
                throw interrupt;
            };
            try (var demuxer = HlsDemuxer.open(playlist, DemuxerOptions.builder().dataReferences(server).build(),
                    HlsDemuxerOptions.builder().followLive(true).liveFromFirstSegment(true).sleeper(interrupting)
                            .build())) {
                var failure = assertThrows(InterruptedException.class, () -> {
                    while (demuxer.read() != null) {
                        // read until the first reload
                    }
                });
                assertSame(interrupt, failure, "neither wrapped nor replaced");
            }
        }
    }

    @Nested
    @DisplayName("Low-Latency HLS")
    class LowLatency {
        /**
         * Builds the versions of a Low-Latency playlist from a media playlist of the packager: its segments become the
         * partial segments, each pair the parts of one segment, whose file joins them.
         *
         * @param files the files of the packaged presentation, which receive the joined segments
         * @param playlist the media playlist
         * @param source the versions of the media playlist the packager wrote
         * @param blocking whether the server can block, the playlists then carrying a preload hint
         * @param partsKept how many of the last segments keep their parts listed, besides the one being made
         * @return the versions, one per part published, the last one ended
         */
        private static List<String> versions(Map<String, byte[]> files, String playlist, List<String> source,
                                             boolean blocking, int partsKept) throws MediaException.Malformed,
                MediaException.Unsupported.Feature, MediaException.LimitExceeded {
            var parsed = HlsPlaylist.media(HlsPlaylist.lines(source.getLast(), MediaLimits.DEFAULT), "", MediaLimits.DEFAULT);
            var segments = parsed.segments();
            var map = segments.getFirst().section();
            var partTarget = segments.stream().mapToLong(HlsPlaylist.Segment::durationMicros).max().orElseThrow();
            var count = segments.size() / 2 * 2;
            for (var index = 0; index < count; index += 2) {
                var joined = new ByteArrayOutputStream();
                joined.writeBytes(files.get(segments.get(index).uri()));
                joined.writeBytes(files.get(segments.get(index + 1).uri()));
                files.put(playlist + "-full" + index / 2 + ".m4s", joined.toByteArray());
            }
            IntFunction<String> part = index -> "#EXT-X-PART:DURATION=" + segments.get(index).durationMicros() / 1e6
                    + ",URI=\"" + segments.get(index).uri() + "\",INDEPENDENT=YES\n";
            var versions = new ArrayList<String>();
            for (var published = 1; published <= count; published++) {
                var text = new StringBuilder("#EXTM3U\n#EXT-X-VERSION:9\n#EXT-X-TARGETDURATION:"
                        + (2 * partTarget + 999_999) / 1_000_000 + "\n#EXT-X-PART-INF:PART-TARGET=" + partTarget / 1e6
                        + "\n#EXT-X-SERVER-CONTROL:" + (blocking ? "CAN-BLOCK-RELOAD=YES," : "") + "PART-HOLD-BACK="
                        + 3 * partTarget / 1e6 + "\n#EXT-X-MEDIA-SEQUENCE:0\n#EXT-X-MAP:URI=\"" + map.uri() + "\"\n");
                var complete = published / 2;
                for (var full = 0; full < complete; full++) {
                    if (full >= complete - partsKept) {
                        text.append(part.apply(2 * full)).append(part.apply(2 * full + 1));
                    }
                    text.append("#EXTINF:").append((segments.get(2 * full).durationMicros()
                            + segments.get(2 * full + 1).durationMicros()) / 1e6).append(",\n").append(playlist)
                            .append("-full").append(full).append(".m4s\n");
                }
                if (published % 2 == 1) {
                    text.append(part.apply(published - 1));
                }
                if (published == count) {
                    text.append("#EXT-X-ENDLIST\n");
                } else if (blocking) {
                    text.append("#EXT-X-PRELOAD-HINT:TYPE=PART,URI=\"").append(segments.get(published).uri())
                            .append("\"\n");
                }
                versions.add(text.toString());
            }
            return versions;
        }

        private static Map<String, List<String>> lowLatency(Recording recording, boolean blocking, int partsKept)
                throws MediaException.Malformed, MediaException.Unsupported.Feature, MediaException.LimitExceeded {
            var versions = new HashMap<String, List<String>>();
            for (var playlist : recording.mediaPlaylists()) {
                versions.put(playlist, versions(recording.files(), playlist, recording.versions().get(playlist),
                        blocking, partsKept));
            }
            return versions;
        }

        private static Recording packaged() throws IOException, MediaException, InterruptedException {
            return record(PackagingOptions.hlsCmaf().toBuilder().presentation(PackagingOptions.Presentation.LIVE)
                    .windowSegments(1000).build());
        }

        @ParameterizedTest(name = "blocking {0}")
        @ValueSource(booleans = {true, false})
        @DisplayName("read the parts of the segment being made, then the segments, as the ended playlist gives them")
        void parts(boolean blocking) throws IOException, MediaException, InterruptedException {
            var recording = packaged();
            var versions = lowLatency(recording, blocking, 2);
            var playlist = recording.mediaPlaylists().getFirst();
            var server = new Server(recording.files(), versions, 0, 1);
            var waits = new Waits();
            var followed = follow(server, playlist, HlsLiveTest.live(waits).liveFromFirstSegment(true).build());
            var files = new HashMap<>(recording.files());
            files.put(playlist, versions.get(playlist).getLast().getBytes(StandardCharsets.UTF_8));
            assertSamePackets(ended(files, playlist), followed);
            var partTarget = HlsPlaylist.media(HlsPlaylist.lines(versions.get(playlist).getFirst(), MediaLimits.DEFAULT), "", MediaLimits.DEFAULT)
                    .partTargetMicros();
            if (blocking) {
                assertEquals(List.of(), waits.waits);
                var requests = server.requests(playlist);
                assertTrue(requests.stream().skip(1).allMatch(request -> request.contains("_HLS_part=")), requests
                        .toString());
                // a hinted part read before the playlist lists it spares the reload that would list it
                assertTrue(requests.size() < versions.get(playlist).size(), requests.size() + " reloads");
            } else {
                assertFalse(waits.waits.isEmpty());
                for (var wait : waits.waits) {
                    assertEquals(Duration.ofNanos(partTarget * 1000), wait, "the part target duration");
                }
            }
        }

        @Test
        @DisplayName("read a live playlist that is not followed as far as it lists, the parts of the segment being made "
                + "included")
        void asListed() throws IOException, MediaException, InterruptedException {
            var recording = packaged();
            var versions = lowLatency(recording, true, 2);
            var playlist = recording.mediaPlaylists().getFirst();
            var list = versions.get(playlist);
            // a version with a trailing part: an odd number of parts published
            var index = list.size() / 2 % 2 == 0 ? list.size() / 2 : list.size() / 2 + 1;
            var files = new HashMap<>(recording.files());
            files.put(playlist, list.get(index).getBytes(StandardCharsets.UTF_8));
            var listed = ended(files, playlist);
            files.put("parts.m3u8", LowLatency.endedBefore(recording.versions().get(playlist).getLast(), index + 1)
                    .getBytes(StandardCharsets.UTF_8));
            assertSamePackets(ended(files, "parts.m3u8"), listed);
            var withoutParts = HlsDemuxer.open(playlist, DemuxerOptions.builder().dataReferences(reference ->
                    Optional.ofNullable(files.get(reference.location())).map(MediaSource::of)).build(),
                    HlsDemuxerOptions.builder().partialSegments(false).build());
            files.put("segments.m3u8", LowLatency.endedBefore(recording.versions().get(playlist).getLast(), index)
                    .getBytes(StandardCharsets.UTF_8));
            assertSamePackets(ended(files, "segments.m3u8"), read(withoutParts));
        }

        @Test
        @DisplayName("read a segment whose parts are no longer listed without the frames its parts gave")
        void partsGone() throws IOException, MediaException, InterruptedException {
            var recording = packaged();
            var versions = lowLatency(recording, false, 0);
            var playlist = recording.mediaPlaylists().getFirst();
            // a reload two versions on lists the segment complete without its parts, one of which was read
            var server = new Server(recording.files(), versions, 0, 2);
            var followed = follow(server, playlist, HlsLiveTest.live(new Waits()).liveFromFirstSegment(true).build());
            var files = new HashMap<>(recording.files());
            files.put(playlist, versions.get(playlist).getLast().getBytes(StandardCharsets.UTF_8));
            assertSamePackets(ended(files, playlist), followed);
        }

        @Test
        @DisplayName("start at the last independent part a part hold-back before the end")
        void partHoldBack() throws IOException, MediaException, InterruptedException {
            var recording = packaged();
            var versions = lowLatency(recording, true, 2);
            var playlist = recording.mediaPlaylists().getFirst();
            var list = versions.get(playlist);
            var first = list.size() / 2 + (list.size() / 2 % 2 == 0 ? 1 : 0);
            var server = new Server(recording.files(), versions, first, 1);
            var followed = follow(server, playlist, HlsLiveTest.live(new Waits()).build());
            var start = HlsPlaylist.media(HlsPlaylist.lines(list.get(first), MediaLimits.DEFAULT), "", MediaLimits.DEFAULT);
            var target = start.endMicros() - start.control().partHoldBackMicros();
            HlsPlaylist.Part chosen = null;
            for (var candidate : start.parts()) {
                if (candidate.segment().positionMicros() <= target) {
                    chosen = candidate;
                }
            }
            assertTrue(chosen != null);
            // the ended playlist from the chosen part's segment, less the packets of the parts before it
            var files = new HashMap<>(recording.files());
            files.put(playlist, list.getLast().getBytes(StandardCharsets.UTF_8));
            var all = ended(files, playlist);
            var partFile = chosen.segment().uri();
            var skipped = new ArrayList<HlsPlaylist.Segment>();
            for (var segment : HlsPlaylist.media(HlsPlaylist.lines(recording.versions().get(playlist).getLast(), MediaLimits.DEFAULT), "", MediaLimits.DEFAULT)
                    .segments()) {
                if (segment.uri().equals(partFile)) {
                    break;
                }
                skipped.add(segment);
            }
            files.put("before.m3u8", endedBefore(recording.versions().get(playlist).getLast(), skipped.size())
                    .getBytes(StandardCharsets.UTF_8));
            var before = ended(files, "before.m3u8").packets().size();
            assertSamePackets(new Read(all.tracks(), all.packets().subList(before, all.packets().size()), List.of()),
                    followed);
        }

        /** Returns a media playlist of the packager cut to its first segments, ended. */
        private static String endedBefore(String playlist, int segments) {
            var text = new StringBuilder();
            var count = 0;
            for (var line : playlist.lines().toList()) {
                if (line.equals("#EXT-X-ENDLIST")) {
                    continue;
                }
                if (line.startsWith("#EXTINF") && count == segments) {
                    break;
                }
                if (!line.isBlank() && !line.startsWith("#")) {
                    count++;
                }
                text.append(line).append('\n');
            }
            return text.append("#EXT-X-ENDLIST\n").toString();
        }
    }
}
