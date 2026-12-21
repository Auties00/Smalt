package com.github.auties00.smalt.container.dash;

import com.github.auties00.smalt.MediaLimits;
import com.github.auties00.smalt.container.ContainerProbe;
import com.github.auties00.smalt.container.DemuxerOptions;
import com.github.auties00.smalt.container.internal.SegmentSource;
import com.github.auties00.smalt.container.mp4.Mp4Demuxer;
import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.io.DataReferenceResolver;
import com.github.auties00.smalt.io.MediaSource;
import com.github.auties00.smalt.testkit.Conformance;
import com.github.auties00.smalt.testkit.container.PresentationSamples;
import com.github.auties00.smalt.testkit.io.InterruptedFiles;
import com.github.auties00.smalt.testkit.io.InterruptedReaders;
import com.github.auties00.smalt.track.Packet;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.InstantSource;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Optional;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Follows dynamic DASH manifests on a clock the waits advance: DASH-IF livesim2's two-period stream from near its live
 * edge across its period boundary, the manifest reloaded every {@code minimumUpdatePeriod} (from its
 * {@code Location} when it names one) until a reload gives the presentation an end, which must give the packets of
 * each representation's segments joined (which ffprobe agrees with, see the third-party DASH tests); and a manifest
 * whose segments stop coming, which ends after the stall timeout.
 */
@DisplayName("DASH live following")
class DashLiveTest {
    private static final String PREFIX = "dash-livesim2-periods_60-testpic_2s-";

    /** The livesim2 segments hosted, by representation. */
    private static final long FIRST = 897817497L;
    private static final long LAST = 897817503L;

    /** A clock that the sleeper advances. */
    private static final class Clock implements InstantSource {
        private Instant now;
        private Duration slept = Duration.ZERO;

        Clock(Instant now) {
            this.now = now;
        }

        @Override
        public Instant instant() {
            return now;
        }

        void sleep(Duration duration) {
            assertTrue(duration.isPositive(), duration.toString());
            now = now.plus(duration);
            slept = slept.plus(duration);
        }
    }

    private static byte[] bytes(Path file) throws IOException {
        return Files.readAllBytes(file);
    }

    private static List<Packet> packets(DashDemuxer demuxer) throws IOException, MediaException, InterruptedException {
        var packets = new ArrayList<Packet>();
        for (var packet = demuxer.read(); packet != null; packet = demuxer.read()) {
            packets.add(packet);
        }
        return packets;
    }

    /** The livesim2 segments, resolved by their names in the manifest. */
    private static Optional<MediaSource> segment(String location) throws IOException {
        var name = PREFIX + location.replace('/', '-');
        return Conformance.listed(name) ? Optional.of(MediaSource.of(Conformance.vector(name))) : Optional.empty();
    }

    /** The packets of a representation's hosted segments joined. */
    private static List<Packet> joined(String representation) throws IOException, MediaException, InterruptedException {
        var parts = new ArrayList<SegmentSource.Part>();
        parts.add(SegmentSource.Part.of(representation + "/init.mp4"));
        for (var number = FIRST; number <= LAST; number++) {
            parts.add(SegmentSource.Part.of(representation + "/" + number + ".m4s"));
        }
        try (var source = new SegmentSource(parts, reference -> segment(reference.location()), MediaLimits.DEFAULT);
             var demuxer = new Mp4Demuxer(source)) {
            return ContainerProbe.demuxAll(demuxer).order();
        }
    }

    /**
     * Follows the livesim2 stream from half a second after its second period starts.
     *
     * @param edit rewrites the manifest served
     * @param dashOptions the options, the clock and sleeper set here
     * @param fetches receives the manifests requested
     * @return the packets of each representation, by track
     */
    private static List<List<Packet>> follow(Function<String, String> edit, DashDemuxerOptions.Builder dashOptions,
                                             List<String> fetches, Clock clock) throws Exception {
        return follow(edit, dashOptions, fetches, clock, new InterruptedFiles(), false, Duration.ZERO);
    }

    private static List<List<Packet>> follow(Function<String, String> edit, DashDemuxerOptions.Builder dashOptions,
                                             List<String> fetches, Clock clock, InterruptedFiles interrupts,
                                             boolean interrupted) throws Exception {
        return follow(edit, dashOptions, fetches, clock, interrupts, interrupted, Duration.ZERO);
    }

    /**
     * Follows the livesim2 stream, its server's clock {@code skew} ahead of the demuxer's, which a direct
     * {@code UTCTiming} element of every version of the manifest then gives.
     */
    private static List<List<Packet>> follow(Function<String, String> edit, DashDemuxerOptions.Builder dashOptions,
                                             List<String> fetches, Clock clock, InterruptedFiles interrupts,
                                             boolean interrupted, Duration skew) throws Exception {
        var original = new String(bytes(Conformance.vector(PREFIX + "Manifest.mpd")), StandardCharsets.UTF_8);
        assertTrue(original.contains("minimumUpdatePeriod=\"PT2S\""), original);
        var requested = new ArrayList<String>();
        // the server ends the presentation after the last segment hosted, from the reload after seven seconds
        var ending = Instant.parse("2026-11-25T19:30:07Z").minus(skew);
        DataReferenceResolver resolver = reference -> {
            var location = reference.location();
            if (location.endsWith(".mpd")) {
                fetches.add(location + "@" + clock.instant());
                var text = edit.apply(original);
                if (!skew.isZero()) {
                    text = text.replaceFirst("<UTCTiming [^>]*?(/>|>[^<]*</UTCTiming>)", "<UTCTiming schemeIdUri="
                            + "\"urn:mpeg:dash:utc:direct:2014\" value=\"" + clock.instant().plus(skew) + "\"/>");
                }
                if (!clock.instant().isBefore(ending)) {
                    text = text.replace("type=\"dynamic\"", "type=\"dynamic\" mediaPresentationDuration=\""
                            + "PT498787H30M8S\"");
                }
                return Optional.of(MediaSource.of(text.getBytes(StandardCharsets.UTF_8)));
            }
            requested.add(location);
            return segment(location);
        };
        var options = DemuxerOptions.builder().dataReferences(interrupts.of(resolver)).build();
        var built = dashOptions.followLive(true).clock(clock).sleeper(duration -> {
            interrupts.point();
            clock.sleep(duration);
        }).build();
        var tracks = new ArrayList<List<Packet>>();
        try (var demuxer = DashDemuxer.open("Manifest.mpd", options, built)) {
            assertEquals(2, demuxer.tracks().size());
            assertEquals(-1, demuxer.durationMicros());
            assertFalse(demuxer.isSeekable());
            var all = new ArrayList<Packet>();
            while (true) {
                var packet = interrupted ? InterruptedReaders.insist("read", interrupts, demuxer::read)
                        : demuxer.read();
                if (packet == null) {
                    break;
                }
                all.add(packet);
            }
            for (var track : demuxer.tracks()) {
                tracks.add(all.stream().filter(packet -> packet.trackId() == track.id()).toList());
            }
        }
        for (var representation : List.of("A48", "V300")) {
            var segments = requested.stream().filter(location -> location.startsWith(representation + "/")
                    && !location.endsWith("init.mp4")).distinct().toList();
            var expected = new ArrayList<String>();
            for (var number = FIRST; number <= LAST; number++) {
                expected.add(representation + "/" + number + ".m4s");
            }
            assertEquals(expected, segments, representation);
        }
        return tracks;
    }

    private static void assertSame(List<Packet> expected, List<Packet> actual, String label) {
        assertEquals(expected.size(), actual.size(), label + " packet count");
        for (var index = 0; index < expected.size(); index++) {
            assertArrayEquals(expected.get(index).data(), actual.get(index).data(), label + " packet " + index);
            assertEquals(expected.get(index).pts(), actual.get(index).pts(), label + " packet " + index);
            assertEquals(expected.get(index).dts(), actual.get(index).dts(), label + " packet " + index);
        }
    }

    @Test
    @DisplayName("goes on after an interrupt of any request, read or wait as if there had been none")
    void interrupted() throws Exception {
        var clock = new Clock(Instant.parse("2026-11-25T19:30:00.500Z"));
        var tracks = follow(Function.identity(), DashDemuxerOptions.builder(), new ArrayList<>(), clock,
                new InterruptedFiles(), true);
        assertSame(joined("A48"), tracks.get(0), "A48");
        assertSame(joined("V300"), tracks.get(1), "V300");
    }

    @ParameterizedTest(name = "from the first segment: {0}")
    @ValueSource(booleans = {false, true})
    @DisplayName("follows livesim2's two periods from near the live edge, or the time-shift buffer's start, to its end")
    void periods(boolean fromFirst) throws Exception {
        var clock = new Clock(Instant.parse("2026-11-25T19:30:00.500Z"));
        var fetches = new ArrayList<String>();
        // three maximum segment durations behind the clock, or a time-shift buffer of six seconds: segment 497
        Function<String, String> edit = fromFirst ? text -> text.replace("timeShiftBufferDepth=\"PT1M\"",
                "timeShiftBufferDepth=\"PT6S\"") : Function.identity();
        var tracks = follow(edit, DashDemuxerOptions.builder().liveFromFirstSegment(fromFirst), fetches, clock);
        assertSame(joined("A48"), tracks.get(0), "A48");
        assertSame(joined("V300"), tracks.get(1), "V300");
        // the last segment became available at eight seconds, and the manifest was reloaded every two seconds
        assertTrue(!clock.instant().isBefore(Instant.parse("2026-11-25T19:30:08Z")), clock.instant().toString());
        assertTrue(fetches.size() >= 4, fetches.toString());
    }

    @Test
    @DisplayName("corrects its clock by the direct UTCTiming of the manifest")
    void utcTiming() throws Exception {
        // the demuxer's clock is half a minute behind the server's, which serves the stream as in periods()
        var skew = Duration.ofSeconds(30);
        var clock = new Clock(Instant.parse("2026-11-25T19:30:00.500Z").minus(skew));
        var fetches = new ArrayList<String>();
        var tracks = follow(Function.identity(), DashDemuxerOptions.builder(), fetches, clock, new InterruptedFiles(),
                false, skew);
        assertSame(joined("A48"), tracks.get(0), "A48");
        assertSame(joined("V300"), tracks.get(1), "V300");
        assertTrue(!clock.instant().plus(skew).isBefore(Instant.parse("2026-11-25T19:30:08Z")),
                clock.instant().toString());
    }

    @Test
    @DisplayName("reloads the manifest from its Location")
    void location() throws Exception {
        var clock = new Clock(Instant.parse("2026-11-25T19:30:00.500Z"));
        var fetches = new ArrayList<String>();
        follow(text -> text.replace("<UTCTiming", "<Location>next/../Manifest2.mpd</Location><UTCTiming"),
                DashDemuxerOptions.builder(), fetches, clock);
        assertTrue(fetches.getFirst().startsWith("Manifest.mpd@"), fetches.toString());
        assertTrue(fetches.stream().skip(1).allMatch(fetch -> fetch.startsWith("Manifest2.mpd@")), fetches.toString());
    }

    @Test
    @DisplayName("ends a manifest whose segments stop coming after the stall timeout")
    void stall() throws Exception {
        var sample = PresentationSamples.of("dash-template", Long.MAX_VALUE);
        var files = new LinkedHashMap<String, byte[]>(sample.files());
        var manifest = """
                <?xml version="1.0"?>
                <MPD xmlns="urn:mpeg:dash:schema:mpd:2011" type="dynamic" minimumUpdatePeriod="PT1S" \
                availabilityStartTime="2026-01-01T00:00:00Z" publishTime="2026-01-01T00:00:01Z">
                  <Period id="p" start="PT0S">
                    <AdaptationSet mimeType="video/mp4" contentType="video">
                      <SegmentTemplate timescale="15360" initialization="clip_video_init.mp4"
                          media="clip_video_$Number%05d$.m4s" startNumber="1">
                        <SegmentTimeline><S t="0" d="7680" r="1"/></SegmentTimeline>
                      </SegmentTemplate>
                      <Representation id="v" bandwidth="1"/>
                    </AdaptationSet>
                  </Period>
                </MPD>
                """;
        files.put("live.mpd", manifest.getBytes(StandardCharsets.UTF_8));
        var clock = new Clock(Instant.parse("2026-01-01T00:00:01.500Z"));
        DataReferenceResolver resolver = reference -> Optional.ofNullable(files.get(reference.location()))
                .map(MediaSource::of);
        var options = DemuxerOptions.builder().dataReferences(resolver).build();
        var dashOptions = DashDemuxerOptions.builder().followLive(true).liveFromFirstSegment(true)
                .liveStallTimeout(Duration.ofSeconds(5)).clock(clock).sleeper(clock::sleep).build();
        try (var demuxer = DashDemuxer.open("live.mpd", options, dashOptions)) {
            var video = packets(demuxer);
            var parts = new ArrayList<SegmentSource.Part>();
            for (var name : List.of("clip_video_init.mp4", "clip_video_00001.m4s", "clip_video_00002.m4s")) {
                parts.add(SegmentSource.Part.of(name));
            }
            try (var source = new SegmentSource(parts, resolver, MediaLimits.DEFAULT);
                 var direct = new Mp4Demuxer(source)) {
                assertSame(ContainerProbe.demuxAll(direct).order(), video, "video");
            }
        }
        assertTrue(clock.slept.compareTo(Duration.ofSeconds(5)) >= 0 && clock.slept.compareTo(Duration.ofSeconds(7))
                <= 0, clock.slept.toString());
        // a source has no location to reload a manifest that changes from
        assertThrows(MediaException.Unsupported.class, () -> new DashDemuxer(MediaSource.of(manifest.getBytes(
                StandardCharsets.UTF_8)), options, dashOptions));
        // read as far as it lists, the manifest needs no location
        try (var demuxer = new DashDemuxer(MediaSource.of(manifest.getBytes(StandardCharsets.UTF_8)), options)) {
            assertEquals(1, demuxer.tracks().size());
        }
    }

    @Test
    @DisplayName("reloads a manifest that does not update by period when a segment carries an MPD validity event")
    void mpdEvent() throws Exception {
        var sample = PresentationSamples.of("dash-template", Long.MAX_VALUE);
        var files = new LinkedHashMap<String, byte[]>(sample.files());
        assertTrue(files.containsKey("clip_video_00003.m4s"));
        // the second segment opens with an event message box of the MPD validity expiration scheme (clause 5.10.4)
        var event = com.github.auties00.smalt.container.EventMessage.of("urn:mpeg:dash:event:2012", "1", 15360,
                7680, com.github.auties00.smalt.container.EventMessage.UNKNOWN_DURATION, 1, new byte[0]);
        var second = new java.io.ByteArrayOutputStream();
        second.writeBytes(event.toBox());
        second.writeBytes(files.get("clip_video_00002.m4s"));
        files.put("evented_00002.m4s", second.toByteArray());
        var template = """
                <?xml version="1.0"?>
                <MPD xmlns="urn:mpeg:dash:schema:mpd:2011" type="%s" \
                availabilityStartTime="2026-01-01T00:00:00Z" publishTime="2026-01-01T00:00:01Z">
                  <Period id="p" start="PT0S">
                    <AdaptationSet mimeType="video/mp4" contentType="video">
                      <InbandEventStream schemeIdUri="urn:mpeg:dash:event:2012" value="1"/>
                      <SegmentTemplate timescale="15360" initialization="clip_video_init.mp4"
                          media="$Number%%05d$.m4s" startNumber="1">
                        <SegmentTimeline><S t="0" d="7680" r="%d"/></SegmentTimeline>
                      </SegmentTemplate>
                      <Representation id="v" bandwidth="1"/>
                    </AdaptationSet>
                  </Period>
                </MPD>
                """;
        var versions = List.of(template.formatted("dynamic", 1), template.formatted("static", 2));
        var fetches = new ArrayList<String>();
        var clock = new Clock(Instant.parse("2026-01-01T00:00:01.500Z"));
        DataReferenceResolver resolver = reference -> {
            var location = reference.location();
            if (location.equals("live.mpd")) {
                fetches.add(location);
                return Optional.of(MediaSource.of(versions.get(Math.min(fetches.size(), 2) - 1)
                        .getBytes(StandardCharsets.UTF_8)));
            }
            var name = location.equals("00001.m4s") ? "clip_video_00001.m4s"
                    : location.equals("00002.m4s") ? "evented_00002.m4s"
                    : location.equals("00003.m4s") ? "clip_video_00003.m4s" : location;
            return Optional.ofNullable(files.get(name)).map(MediaSource::of);
        };
        var options = DemuxerOptions.builder().dataReferences(resolver).build();
        var dashOptions = DashDemuxerOptions.builder().followLive(true).liveFromFirstSegment(true).clock(clock)
                .sleeper(clock::sleep).build();
        try (var demuxer = DashDemuxer.open("live.mpd", options, dashOptions)) {
            assertEquals(List.of("urn:mpeg:dash:event:2012"), demuxer.representations().getFirst()
                    .inbandEventSchemes());
            var video = packets(demuxer);
            var parts = new ArrayList<SegmentSource.Part>();
            for (var name : List.of("clip_video_init.mp4", "clip_video_00001.m4s", "clip_video_00002.m4s",
                    "clip_video_00003.m4s")) {
                parts.add(SegmentSource.Part.of(name));
            }
            try (var source = new SegmentSource(parts, resolver, MediaLimits.DEFAULT);
                 var direct = new Mp4Demuxer(source)) {
                assertSame(ContainerProbe.demuxAll(direct).order(), video, "video");
            }
            assertTrue(demuxer.eventMessages().stream().anyMatch(found -> found.schemeIdUri()
                    .equals("urn:mpeg:dash:event:2012")), demuxer.eventMessages().toString());
        }
        assertEquals(2, fetches.size(), "the manifest is reloaded once, for the event");
        assertEquals(Duration.ZERO, clock.slept, "the event reloads at once");
    }

    @Test
    @DisplayName("checks its options")
    void options() {
        assertThrows(IllegalArgumentException.class, () -> DashDemuxerOptions.builder()
                .liveStallTimeout(Duration.ZERO).build());
        assertThrows(IllegalArgumentException.class, () -> DashDemuxerOptions.builder()
                .preferredLanguages(List.of(" ")).build());
        assertThrows(IllegalArgumentException.class, () -> DashDemuxerOptions.RepresentationSelector
                .bandwidthAtMost(-1));
        var options = DashDemuxerOptions.builder().followLive(true).preferredLanguages(List.of("EN")).build();
        assertEquals(List.of("en"), options.preferredLanguages());
        assertEquals(options, options.toBuilder().build());
        assertEquals(DashDemuxerOptions.defaults(), options.toBuilder().followLive(false).preferredLanguages(List.of())
                .build());
        assertTrue(options.toString().contains("live=true"), options.toString());
    }
}
