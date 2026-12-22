package com.github.auties00.smalt.container.packaging;

import com.github.auties00.smalt.container.Containers;
import com.github.auties00.smalt.container.DemuxerOptions;
import com.github.auties00.smalt.container.dash.DashDemuxer;
import com.github.auties00.smalt.container.dash.DashDemuxerOptions;
import com.github.auties00.smalt.container.hls.HlsDemuxer;
import com.github.auties00.smalt.container.hls.HlsDemuxerOptions;
import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.io.DataReferenceResolver;
import com.github.auties00.smalt.io.MediaSink;
import com.github.auties00.smalt.io.MediaSource;
import com.github.auties00.smalt.testkit.Fixtures;
import com.github.auties00.smalt.testkit.validate.Validators;
import com.github.auties00.smalt.track.Packet;
import com.github.auties00.smalt.track.TrackKind;
import java.io.IOException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.ByteArrayOutputStream;
import java.io.StringReader;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Pattern;
import javax.xml.parsers.DocumentBuilderFactory;
import org.w3c.dom.Element;
import org.xml.sax.InputSource;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Packages encodes as Low-Latency HLS (rfc8216bis) and low-latency DASH (DASH-IF IOP low-latency modes) events, through
 * an output that validates every playlist and manifest the moment it is written against the files on disk then: parts
 * that never exceed the part target and, but the last of a segment, last at least 85% of it, parts that add up to
 * their segment's duration and bytes, preload hints that name the part written next, rendition reports that never run
 * ahead of the playlists they name, and manifests whose segments are available a segment less one part early. The
 * presentations read back (Smalt's demuxers, ffmpeg as the oracle) give the input's packets, and a player following
 * the playlists through {@link LowLatencyPlaylists} with blocking reloads, while the presentation is packaged on
 * another thread, reads every packet.
 */
@DisplayName("Packager low latency")
class PackagerLowLatencyTest {
    private static final Instant START = Instant.parse("2026-01-01T00:00:00Z");

    private static final Pattern PART = Pattern.compile("#EXT-X-PART:DURATION=([0-9.]+),URI=\"([^\"]+)\"");

    private static final Pattern HINT = Pattern.compile("#EXT-X-PRELOAD-HINT:TYPE=PART,URI=\"([^\"]+)\"(?:,BYTERANGE-START=(\\d+))?");

    /** Records every version and validates it on the spot. */
    private static Presentations.Recording recording(Path directory) {
        return new Presentations.Recording(directory, (name, bytes) -> {
            if (name.endsWith(".m3u8")) {
                Validators.assertValidHls(directory.resolve(name));
            } else if (name.endsWith(".mpd")) {
                Validators.assertValidDash(directory.resolve(name));
            }
        });
    }

    private static PackagingResult pack(PackageOutput output, PackagingOptions options, Path input) throws IOException,
            MediaException, InterruptedException {
        try (var source = MediaSource.of(input)) {
            return Packager.pack(List.of(Rendition.of("v", source)), output, options);
        }
    }

    private static int count(String text, String regex) {
        var matcher = Pattern.compile(regex).matcher(text);
        var count = 0;
        while (matcher.find()) {
            count++;
        }
        return count;
    }

    /** Returns the part tags of a playlist. */
    private static List<String> partLines(String playlist) {
        return playlist.lines().filter(line -> line.startsWith("#EXT-X-PART:")).toList();
    }

    /** Returns the URIs of the parts a playlist lists. */
    private static List<String> partUris(String playlist) {
        var uris = new ArrayList<String>();
        var matcher = PART.matcher(playlist);
        while (matcher.find()) {
            uris.add(matcher.group(2));
        }
        return uris;
    }

    /** Counts the movie fragment boxes at the top level of a file. */
    private static int fragments(byte[] file) {
        var count = 0;
        for (var offset = 0; offset + 8 <= file.length; ) {
            var size = ByteBuffer.wrap(file, offset, 4).getInt();
            if (new String(file, offset + 4, 4, StandardCharsets.ISO_8859_1).equals("moof")) {
                count++;
            }
            offset += size;
        }
        return count;
    }

    @ParameterizedTest(name = "byte ranges: {0}")
    @ValueSource(booleans = {false, true})
    @DisplayName("write Low-Latency HLS playlists after every part, whose hints name the next part")
    void hls(boolean byteRanges) throws IOException, MediaException, InterruptedException {
        var input = Presentations.video("320x240", "400k", 30, 4);
        var directory = Presentations.directory("ll-hls-" + byteRanges);
        var output = recording(directory);
        var options = PackagingOptions.hlsCmaf().toBuilder().segmentMicros(1_000_000).byteRanges(byteRanges)
                .presentation(PackagingOptions.Presentation.EVENT).programDateTime(START).lowLatency(200_000)
                .build();
        pack(output, options, input);
        var versions = output.texts("v_video.m3u8");
        // five parts per one-second segment, a version per part and per segment, then the complete playlist
        assertTrue(versions.size() >= 20, versions.size() + " versions");
        var parts = new ArrayList<String>();
        // the hints written after the last part name a part the end of the presentation never writes
        var finalPart = partLines(versions.getLast()).getLast();
        for (var index = 0; index < versions.size(); index++) {
            var version = versions.get(index);
            var last = index == versions.size() - 1;
            assertTrue(version.contains("#EXT-X-SERVER-CONTROL:CAN-BLOCK-RELOAD=YES,PART-HOLD-BACK=0.600000\n"),
                    version);
            assertTrue(version.contains("#EXT-X-PART-INF:PART-TARGET=0.200000\n"), version);
            assertTrue(version.contains("#EXT-X-TARGETDURATION:1\n"), "the target never changes: " + version);
            assertEquals(!last, version.contains("#EXT-X-PRELOAD-HINT"), version);
            var matcher = PART.matcher(version);
            while (matcher.find()) {
                if (!byteRanges && !parts.contains(matcher.group(2))) {
                    parts.add(matcher.group(2));
                }
            }
            var hint = HINT.matcher(version);
            if (!last) {
                assertTrue(hint.find(), version);
                if (partLines(version).contains(finalPart)) {
                    continue;
                }
                if (byteRanges) {
                    assertEquals("v_video.mp4", hint.group(1));
                    // the next part starts where the file ends now
                    var range = "@" + hint.group(2) + Character.toString(34);
                    assertFalse(version.contains(range), "a hint names a part not listed yet");
                    assertTrue(versions.subList(index + 1, versions.size()).stream()
                            .anyMatch(later -> later.contains(range)), "the hinted byte range starts the next part");
                } else {
                    var hinted = hint.group(1);
                    assertFalse(partUris(version).contains(hinted), "a hint names a part not listed yet");
                    assertTrue(versions.subList(index + 1, versions.size()).stream()
                            .anyMatch(later -> partUris(later).contains(hinted)), "hinted " + hinted);
                }
            }
        }
        var last = versions.getLast();
        assertTrue(last.endsWith("#EXT-X-ENDLIST\n"), last);
        // each playlist reports the other once it has a part; the audio runs a frame past four seconds, into a fifth
        // segment of one part
        assertTrue(last.contains("#EXT-X-RENDITION-REPORT:URI=\"v_audio.m3u8\",LAST-MSN=4,LAST-PART=0\n"), last);
        assertTrue(versions.stream().filter(version -> version.contains("#EXT-X-RENDITION-REPORT:URI=\"v_audio.m3u8\""))
                .count() >= versions.size() - 2, "reports from the first parts on");
        assertEquals(4, count(last, "#EXTINF:"), last);
        if (!byteRanges) {
            assertEquals(20, parts.size(), "five parts per segment: " + parts);
            assertEquals("v_video_part00001.m4s", parts.getFirst());
            for (var segment = 1; segment <= 4; segment++) {
                var bytes = Presentations.read(directory.resolve(String.format("v_video_%05d.m4s", segment)));
                assertEquals(5, fragments(bytes), "segment " + segment + " is five CMAF chunks");
            }
        } else {
            assertEquals(20, fragments(Presentations.read(directory.resolve("v_video.mp4"))),
                    "five CMAF chunks per segment");
        }
        // the audio parts: AAC frames of 21.3 ms, nine to a part
        var audio = output.texts("v_audio.m3u8").getLast();
        var durations = PART.matcher(audio);
        while (durations.find()) {
            var duration = Double.parseDouble(durations.group(1));
            assertTrue(duration <= 0.2, audio);
        }
        assertTrue(audio.contains("#EXT-X-PART:DURATION=0.192000,"), audio);
        Validators.assertValidHls(directory.resolve("master.m3u8"));
        for (var kind : List.of(TrackKind.VIDEO, TrackKind.AUDIO)) {
            var original = Presentations.source(input, kind);
            try (var demuxer = Presentations.hls(directory.resolve("master.m3u8"))) {
                var read = Presentations.streams(demuxer).stream().filter(stream -> stream.track().kind() == kind)
                        .findFirst().orElseThrow();
                Presentations.assertSamePackets(kind.name(), original, read,
                        read.startMicros() - original.startMicros(), true);
            }
        }
        // ffmpeg reads the segments of the ended playlists
        assertEquals(java.util.Set.of("h264", "aac"), java.util.Set.copyOf(Presentations.probe(
                directory.resolve("master.m3u8"))));
        assertEquals(Presentations.packets(input), Presentations.packets(directory.resolve("master.m3u8")));
    }

    @Test
    @DisplayName("write low-latency DASH manifests of chunked segments, available a segment less one part early")
    void dash() throws Exception {
        var input = Presentations.video("320x240", "400k", 30, 4);
        var directory = Presentations.directory("ll-dash");
        var output = recording(directory);
        var options = PackagingOptions.dash().toBuilder().segmentMicros(1_000_000)
                .presentation(PackagingOptions.Presentation.EVENT).programDateTime(START).lowLatency(250_000).build();
        pack(output, options, input);
        var versions = output.texts("manifest.mpd");
        assertTrue(versions.size() >= 4, versions.size() + " versions");
        for (var index = 0; index < versions.size(); index++) {
            var version = versions.get(index);
            var last = index == versions.size() - 1;
            assertTrue(version.contains("http://www.dashif.org/guidelines/low-latency-live-v5"), version);
            assertTrue(version.contains("<ServiceDescription id=\"0\">\n    <Latency target=\"750\" referenceId=\"0\"/>"),
                    version);
            // the video's set and the audio's, each with an identifier of its own
            assertEquals(2, count(version, "<ProducerReferenceTime id=\"[01]\" type=\"encoder\" "
                    + "wallClockTime=\"2026-01-01T00:00:00.000Z\" presentationTime=\"0\">\n        <UTCTiming "
                    + "schemeIdUri=\"urn:mpeg:dash:utc:direct:2014\""), version);
            assertEquals(last ? 0 : 2, count(version, "availabilityTimeOffset=\"0.750000\" "
                    + "availabilityTimeComplete=\"false\""), version);
        }
        // a part takes the frames that fit in 250 ms, seven of 33.3 ms: a second is four such parts and two frames
        for (var segment = 1; segment <= 4; segment++) {
            var bytes = Presentations.read(directory.resolve(String.format("v_video_%05d.m4s", segment)));
            assertEquals(5, fragments(bytes), "segment " + segment + " is five CMAF chunks");
        }
        try (var demuxer = Presentations.dash(directory.resolve("manifest.mpd"))) {
            var streams = Presentations.streams(demuxer);
            for (var kind : List.of(TrackKind.VIDEO, TrackKind.AUDIO)) {
                var original = Presentations.source(input, kind);
                var read = streams.stream().filter(stream -> stream.track().kind() == kind).findFirst().orElseThrow();
                Presentations.assertSamePackets(kind.name(), original, read,
                        read.startMicros() - original.startMicros(), true);
            }
        }
        // ffprobe lists the streams of the manifest's program, then the streams again
        // DASH low latency writes no part files: each segment is its chunks
        try (var listing = Files.list(directory)) {
            assertTrue(listing.noneMatch(file -> file.getFileName().toString().contains("_part")), "no part files");
        }
        // ffmpeg reads every chunk of the joined segments of each stream (it plays a dynamic manifest from the live
        // edge of the wall clock, long past this event)
        for (var kind : List.of(TrackKind.VIDEO, TrackKind.AUDIO)) {
            var name = kind == TrackKind.VIDEO ? "v_video" : "v_audio";
            var joined = new ByteArrayOutputStream();
            joined.writeBytes(Presentations.read(directory.resolve(name + "_init.mp4")));
            for (var segment = 1; Files.exists(directory.resolve(String.format("%s_%05d.m4s", name, segment)));
                 segment++) {
                joined.writeBytes(Presentations.read(directory.resolve(String.format("%s_%05d.m4s", name, segment))));
            }
            var file = directory.resolve(name + "-joined.mp4");
            Files.write(file, joined.toByteArray());
            assertEquals(Presentations.source(input, kind).packets().size(), Presentations.packets(file), name);
        }
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"one period", "two periods", "two timescales", "byte ranges", "live window",
            "two timescales in a live window", "video only in two timescales in a live window"})
    @DisplayName("declare a producer reference time of the same wall clock in every adaptation set of a low-latency "
            + "DASH manifest, trick play and text included, one of which the latency names")
    void dashReferenceTimes(String layout) throws Exception {
        var directory = Presentations.directory("ll-dash-reference-" + layout.replace(' ', '-'));
        var output = recording(directory);
        var options = PackagingOptions.dash().toBuilder().segmentMicros(1_000_000)
                .presentation(PackagingOptions.Presentation.EVENT).programDateTime(START).lowLatency(250_000)
                .trickPlay(true);
        if (!layout.equals("one period")) {
            options.periodStarts(List.of(3_000_000L));
        }
        if (layout.equals("byte ranges")) {
            options.byteRanges(true);
        } else if (layout.endsWith("live window")) {
            // the first period leaves the window, and with it the reference the latency named
            options.presentation(PackagingOptions.Presentation.LIVE).windowSegments(2);
        }
        // a second variant at 25 frames per second counts its time in 1/12800 s, the first in 1/15360 s
        var videoOnly = layout.startsWith("video only");
        var second = layout.contains("two timescales") ? Fixtures.ffmpeg("mp4", List.of("-f", "lavfi", "-i",
                "testsrc2=size=160x120:rate=25:duration=6"), List.of("-c:v", "libx264", "-b:v", "150k", "-g", "25",
                "-keyint_min", "25", "-sc_threshold", "0", "-bf", "0")) : null;
        // without audio and text, no set has representations of one timescale
        var first = videoOnly ? Fixtures.ffmpeg("mp4", List.of("-f", "lavfi", "-i",
                "testsrc2=size=320x240:rate=30:duration=6"), List.of("-c:v", "libx264", "-b:v", "400k", "-g", "30",
                "-keyint_min", "30", "-sc_threshold", "0", "-bf", "0")) : Presentations.video("320x240", "400k", 30);
        try (var video = MediaSource.of(first);
             var text = MediaSource.of(Presentations.text("ll-dash-reference.srt", Presentations.SRT));
             var other = second == null ? null : MediaSource.of(second)) {
            var renditions = new ArrayList<>(List.of(Rendition.of("v", video)));
            if (!videoOnly) {
                renditions.add(Rendition.builder(text).kind(Rendition.Kind.SUBTITLES).name("s").language("en")
                        .build());
            }
            if (other != null) {
                renditions.add(Rendition.of("w", other));
            }
            Packager.pack(renditions, output, options.build());
        }
        var versions = output.texts("manifest.mpd");
        assertTrue(versions.size() >= 4, versions.size() + " versions");
        var listed = new HashSet<String>();
        var timescales = new HashSet<Long>();
        var referenced = new HashSet<String>();
        var periodCounts = new HashSet<Integer>();
        var mixed = false;
        var fellBack = false;
        for (var version : versions) {
            var factory = DocumentBuilderFactory.newInstance();
            factory.setNamespaceAware(true);
            var mpd = factory.newDocumentBuilder().parse(new InputSource(new StringReader(version)))
                    .getDocumentElement();
            var timing = elements(mpd, "UTCTiming").getFirst();
            var ids = new ArrayList<String>();
            var ofSets = new HashSet<String>();
            var leastBandwidth = new HashSet<String>();
            var periodsListed = elements(mpd, "Period");
            for (var period : periodsListed) {
                var start = Duration.parse(period.getAttribute("start"));
                Instant videoClock = null;
                for (var set : elements(period, "AdaptationSet")) {
                    var trick = elements(set, "EssentialProperty").stream().anyMatch(property -> property
                            .getAttribute("schemeIdUri").equals("http://dashif.org/guidelines/trickmode"));
                    var kind = trick ? "trick" : set.getAttribute("contentType");
                    var where = "period " + period.getAttribute("id") + " " + kind + "\n" + version;
                    var shared = elements(set, "ProducerReferenceTime");
                    var setTimescales = new HashSet<Long>();
                    for (var representation : elements(set, "Representation")) {
                        var addressing = elements(representation, "SegmentTemplate");
                        if (addressing.isEmpty()) {
                            addressing = elements(representation, "SegmentList");
                        }
                        var timescale = Long.parseLong(addressing.getFirst().getAttribute("timescale"));
                        setTimescales.add(timescale);
                        var offset = addressing.getFirst().hasAttribute("presentationTimeOffset")
                                ? Long.parseLong(addressing.getFirst().getAttribute("presentationTimeOffset")) : 0;
                        var own = elements(representation, "ProducerReferenceTime");
                        // one reference, of the set or of each representation
                        assertEquals(1, shared.size() + own.size(), where);
                        var reference = shared.isEmpty() ? own.getFirst() : shared.getFirst();
                        if (shared.isEmpty() || representation == elements(set, "Representation").getFirst()) {
                            ids.add(reference.getAttribute("id"));
                        }
                        if (!shared.isEmpty()) {
                            ofSets.add(reference.getAttribute("id"));
                        } else {
                            var bandwidth = Long.parseLong(representation.getAttribute("bandwidth"));
                            if (elements(set, "Representation").stream().allMatch(sibling -> Long.parseLong(sibling
                                    .getAttribute("bandwidth")) >= bandwidth)) {
                                leastBandwidth.add(reference.getAttribute("id"));
                            }
                        }
                        assertEquals("encoder", reference.getAttribute("type"), where);
                        // the wall clock is in the format of the manifest's clock (ISO/IEC 23009-1 clause 5.12)
                        var clock = elements(reference, "UTCTiming");
                        assertEquals(1, clock.size(), where);
                        assertEquals(timing.getAttribute("schemeIdUri"), clock.getFirst().getAttribute("schemeIdUri"),
                                where);
                        assertEquals(timing.getAttribute("value"), clock.getFirst().getAttribute("value"), where);
                        var wallClock = Instant.parse(reference.getAttribute("wallClockTime"));
                        // DASH-IF IOP low-latency modes clause 9.X.4.3: the time of the period's start, produced
                        // at the availability start time plus that start, the wall clock written to the millisecond
                        assertEquals(offset, Long.parseLong(reference.getAttribute("presentationTime")), where);
                        var late = Duration.between(START.plus(start), wallClock).toNanos();
                        assertTrue(late <= 0 && late > -1_000_000, where);
                        if (kind.equals("video")) {
                            videoClock = wallClock;
                        } else if (trick) {
                            assertEquals(videoClock, wallClock, where);
                        }
                    }
                    assertEquals(setTimescales.size() == 1, !shared.isEmpty(), where);
                    mixed |= setTimescales.size() > 1;
                    timescales.addAll(setTimescales);
                    listed.add(kind);
                }
            }
            assertEquals(ids.size(), ids.stream().distinct().count(), "unique identifiers " + ids + "\n" + version);
            var latency = elements(elements(mpd, "ServiceDescription").getFirst(), "Latency").getFirst();
            assertTrue(ids.contains(latency.getAttribute("referenceId")), version);
            // a reference of a set, which applies in one timescale, else that of the representation a player reads
            // the references of its set in the timescale of, the one of least bandwidth
            var named = latency.getAttribute("referenceId");
            assertTrue(ofSets.contains(named) || ofSets.isEmpty() && leastBandwidth.contains(named), version);
            fellBack |= !ofSets.contains(named);
            referenced.add(latency.getAttribute("referenceId"));
            periodCounts.add(periodsListed.size());
        }
        assertEquals(layout.equals("one period") ? Set.of(1) : Set.of(1, 2), periodCounts, versions.getLast());
        assertEquals(videoOnly ? Set.of("video", "trick") : Set.of("video", "audio", "text", "trick"), listed);
        assertEquals(layout.contains("two timescales"), mixed, timescales.toString());
        assertEquals(videoOnly, fellBack, layout);
        // the latency names a reference of a period the window still lists
        assertEquals(layout.endsWith("live window"), referenced.size() > 1, referenced.toString());
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"low latency", "low latency, first server down", "live without low latency"})
    @DisplayName("name the HTTP time sources in the UTCTiming elements of a dynamic DASH manifest and in every "
            + "producer reference time, which Smalt's DASH reader sets its clock by")
    void dashTimeSources(String layout) throws Exception {
        var input = Presentations.video("320x240", "400k", 30, 4);
        var directory = Presentations.directory("ll-dash-time-" + layout.replaceAll("[ ,]+", "-"));
        var output = recording(directory);
        var lowLatency = layout.startsWith("low latency");
        // an ampersand, which the manifest escapes, as in a query of a public time server
        var primary = new TimeSource(TimeSource.Scheme.HTTP_ISO, "https://time.example.com/?iso&ms");
        var secondary = new TimeSource(TimeSource.Scheme.HTTP_XSDATE, "http://clock.example.org:8080/xsdate");
        var builder = PackagingOptions.dash().toBuilder().segmentMicros(1_000_000)
                .presentation(lowLatency ? PackagingOptions.Presentation.EVENT : PackagingOptions.Presentation.LIVE)
                .programDateTime(START).timeSources(List.of(primary, secondary));
        if (lowLatency) {
            builder.lowLatency(250_000);
        } else {
            // the clocks come before the content steering in the manifest (ISO/IEC 23009-1 schema)
            builder.contentSteering(new ContentSteering("https://steering.example.com/manifest.json",
                    List.of(new ContentSteering.Pathway("cdn-a", "cdn-a/")), false));
        }
        var options = builder.build();
        assertEquals(List.of(primary, secondary), options.timeSources());
        assertEquals(options, options.toBuilder().build());
        assertEquals(options.hashCode(), options.toBuilder().build().hashCode());
        assertFalse(options.equals(options.toBuilder().timeSources(List.of(secondary, primary)).build()));
        assertTrue(options.toString().contains("timeSources=" + List.of(primary, secondary)), options.toString());
        pack(output, options, input);
        var versions = output.texts("manifest.mpd");
        assertTrue(versions.size() >= 4, versions.size() + " versions");
        var clocks = "  <UTCTiming schemeIdUri=\"urn:mpeg:dash:utc:http-iso:2014\" "
                + "value=\"https://time.example.com/?iso&amp;ms\"/>\n"
                + "  <UTCTiming schemeIdUri=\"urn:mpeg:dash:utc:http-xsdate:2014\" "
                + "value=\"http://clock.example.org:8080/xsdate\"/>\n";
        for (var version : versions) {
            // the sources in order and no other clock, which the low-latency profile restricts to HTTP time sources
            assertTrue(version.contains(clocks + (lowLatency ? "</MPD>" : "  <ContentSteering ")), version);
            assertEquals(2, count(version, "\n  <UTCTiming "), version);
            assertFalse(version.contains("urn:mpeg:dash:utc:direct"), version);
            // each reference carries the first source, its wallClockTime still an xs:dateTime (DASH-IF IOP low-latency
            // modes clause 9.X.4.3)
            var references = count(version, "<ProducerReferenceTime ");
            assertEquals(lowLatency ? 2 : 0, references, version);
            assertEquals(references, count(version, Pattern.quote("wallClockTime=\"2026-01-01T00:00:00.000Z\" "
                    + "presentationTime=\"0\">\n        <UTCTiming schemeIdUri=\"urn:mpeg:dash:utc:http-iso:2014\" "
                    + "value=\"https://time.example.com/?iso&amp;ms\"/>\n      </ProducerReferenceTime>")), version);
        }
        // the reader, whose clock is an hour behind the time servers', sets it by the first server that answers:
        // every segment is then available, within the time-shift buffer of the live presentation, and none is waited
        // for; the servers stand in for UTC at the end of a presentation packaged as it was produced
        var down = layout.endsWith("server down");
        var served = START.plus(Duration.ofMillis(4_500));
        var asked = new ArrayList<String>();
        DataReferenceResolver resolver = reference -> {
            var location = reference.location();
            if (location.startsWith("http")) {
                asked.add(location);
                if (location.equals(primary.uri())) {
                    return down ? Optional.empty() : Optional.of(MediaSource.of(
                            served.toString().getBytes(StandardCharsets.US_ASCII)));
                }
                if (location.equals(secondary.uri())) {
                    return Optional.of(MediaSource.of(("  " + served + "\n").getBytes(StandardCharsets.US_ASCII)));
                }
                return Optional.empty();
            }
            var file = directory.resolve(location.replaceFirst("^cdn-a/", ""));
            return Files.exists(file) ? Optional.of(MediaSource.of(file)) : Optional.empty();
        };
        var slept = new AtomicReference<>(Duration.ZERO);
        var behind = served.minus(Duration.ofHours(1));
        var dashOptions = DashDemuxerOptions.builder().followLive(true).liveFromFirstSegment(true)
                .liveStallTimeout(Duration.ofSeconds(5)).clock(() -> behind.plus(slept.get()))
                .sleeper(duration -> slept.set(slept.get().plus(duration))).build();
        try (var demuxer = DashDemuxer.open("manifest.mpd", DemuxerOptions.builder().dataReferences(resolver).build(),
                dashOptions)) {
            var streams = Presentations.streams(demuxer);
            for (var kind : List.of(TrackKind.VIDEO, TrackKind.AUDIO)) {
                var original = Presentations.source(input, kind);
                var read = streams.stream().filter(stream -> stream.track().kind() == kind).findFirst().orElseThrow();
                Presentations.assertSamePackets(kind.name(), original, read,
                        read.startMicros() - original.startMicros(), true);
            }
        }
        assertEquals(down ? List.of(primary.uri(), secondary.uri()) : List.of(primary.uri()), asked);
        assertEquals(Duration.ZERO, slept.get());
    }

    @Test
    @DisplayName("write the publish time as the clock of a dynamic DASH manifest without time sources")
    void dashDefaultClock() throws Exception {
        var input = Presentations.video("320x240", "400k", 30, 2);
        var options = PackagingOptions.dash().toBuilder().segmentMicros(1_000_000)
                .presentation(PackagingOptions.Presentation.EVENT).programDateTime(START).lowLatency(250_000).build();
        assertEquals(List.of(), options.timeSources());
        var cleared = options.toBuilder().timeSources(List.of(new TimeSource(TimeSource.Scheme.HTTP_XSDATE,
                "https://time.example.com/"))).timeSources(List.of()).build();
        assertEquals(options, cleared);
        assertFalse(options.toString().contains("timeSources"), options.toString());
        var plain = recording(Presentations.directory("ll-dash-clock"));
        pack(plain, options, input);
        var again = recording(Presentations.directory("ll-dash-clock-cleared"));
        pack(again, cleared, input);
        var versions = plain.texts("manifest.mpd");
        assertEquals(versions, again.texts("manifest.mpd"));
        for (var version : versions) {
            var publish = Pattern.compile("publishTime=\"([^\"]+)\"").matcher(version);
            assertTrue(publish.find(), version);
            var direct = "<UTCTiming schemeIdUri=\"urn:mpeg:dash:utc:direct:2014\" value=\"" + publish.group(1)
                    + "\"/>\n";
            assertEquals(1, count(version, "\n  <UTCTiming "), version);
            assertTrue(version.contains("\n  " + direct), version);
            assertEquals(2, count(version, Pattern.quote("presentationTime=\"0\">\n        " + direct)), version);
        }
    }

    @Test
    @DisplayName("reject a time source that is not an absolute HTTP URL, and time sources outside a dynamic DASH "
            + "manifest or listed twice")
    void rejectsTimeSources() {
        for (var uri : List.of("", "time.example.com/iso", "/iso", "ftp://time.example.com/iso", "https:///iso",
                "https:time.example.com", "mailto:time@example.com", "https://time example.com/",
                "https://time.example.com/\"x\"", "https://time.example.com/<iso>", "https://[bad/",
                "https://time.example.com/a\uFFFFb", "https://time.example.com/a\uFEFFb",
                "https://time.example.com/\u00e9",
                "https://time.example.com/a\tb", "https://time.example.com:99999/", "https://time_server/iso")) {
            assertThrows(IllegalArgumentException.class, () -> new TimeSource(TimeSource.Scheme.HTTP_ISO, uri), uri);
        }
        assertThrows(NullPointerException.class, () -> new TimeSource(null, "https://time.example.com/"));
        assertThrows(NullPointerException.class, () -> new TimeSource(TimeSource.Scheme.HTTP_ISO, null));
        assertEquals("HTTPS://Time.Example.com:8443/iso?x=1&y=2#z", new TimeSource(TimeSource.Scheme.HTTP_XSDATE,
                "HTTPS://Time.Example.com:8443/iso?x=1&y=2#z").uri());
        var source = new TimeSource(TimeSource.Scheme.HTTP_XSDATE, "https://time.example.com/");
        var event = PackagingOptions.dash().toBuilder().presentation(PackagingOptions.Presentation.EVENT);
        assertEquals(List.of(source), event.timeSources(List.of(source)).build().timeSources());
        assertThrows(IllegalArgumentException.class, () -> PackagingOptions.dash().toBuilder()
                .timeSources(List.of(source)).build(), "on demand");
        assertThrows(IllegalArgumentException.class, () -> PackagingOptions.hlsCmaf().toBuilder()
                .presentation(PackagingOptions.Presentation.LIVE).timeSources(List.of(source)).build(), "HLS alone");
        assertThrows(IllegalArgumentException.class, () -> event.timeSources(List.of(source,
                new TimeSource(TimeSource.Scheme.HTTP_XSDATE, "https://time.example.com/"))).build(), "twice");
        assertThrows(NullPointerException.class, () -> event.timeSources(Arrays.asList(source, null)));
    }

    /** Returns the child elements of a name in the DASH namespace. */
    private static List<Element> elements(Element parent, String name) {
        var found = new ArrayList<Element>();
        for (var node = parent.getFirstChild(); node != null; node = node.getNextSibling()) {
            if (node instanceof Element element && name.equals(element.getLocalName())) {
                found.add(element);
            }
        }
        return found;
    }

    @Test
    @DisplayName("serve blocking playlist reloads to a player following the presentation while it is packaged")
    void blockingReloads() throws Exception {
        var input = Presentations.video("320x240", "400k", 30, 4);
        var directory = Presentations.directory("ll-blocking");
        var files = new CompletedFiles(PackageOutput.directory(directory));
        var playlists = LowLatencyPlaylists.of(files);
        var options = PackagingOptions.hlsCmaf().toBuilder().segmentMicros(1_000_000)
                .presentation(PackagingOptions.Presentation.EVENT).lowLatency(200_000).build();
        var failure = new AtomicReference<Throwable>();
        var packager = Thread.ofPlatform().start(() -> {
            try (var source = MediaSource.of(input); var demuxer = Containers.openDemuxer(source);
                 var writer = Packager.open(List.of(Rendition.builder(demuxer.tracks()).name("v").build()),
                         playlists, options)) {
                for (var packet = demuxer.read(); packet != null; packet = demuxer.read()) {
                    writer.writePacket("v", packet);
                    // a live source: a few packets per part
                    Thread.sleep(2);
                }
                writer.finish();
            } catch (Throwable throwable) {
                failure.set(throwable);
            }
        });
        var requests = new ArrayList<String>();
        DataReferenceResolver server = reference -> {
            var location = reference.location();
            synchronized (requests) {
                requests.add(location);
            }
            try {
                if (location.contains(".m3u8")) {
                    var answer = playlists.request(location, Duration.ofSeconds(30));
                    assertEquals(200, answer.status(), location);
                    return answer.playlist().map(text -> MediaSource.of(text.getBytes(StandardCharsets.UTF_8)));
                }
                return files.await(location, Duration.ofSeconds(30)).map(MediaSource::of);
            } catch (InterruptedException exception) {
                throw new IllegalStateException(exception);
            }
        };
        // the master playlist is written once every stream has a segment
        while (playlists.playlist("master.m3u8").isEmpty() && packager.isAlive()) {
            Thread.sleep(5);
        }
        var master = playlists.playlist("master.m3u8").orElseThrow();
        var hlsOptions = HlsDemuxerOptions.defaults().toBuilder().followLive(true).liveFromFirstSegment(true).build();
        List<Packet> video;
        try (var demuxer = HlsDemuxer.open("master.m3u8", DemuxerOptions.builder().dataReferences(server).build(),
                hlsOptions)) {
            var track = demuxer.tracks().stream().filter(candidate -> candidate.kind() == TrackKind.VIDEO)
                    .findFirst().orElseThrow();
            video = new ArrayList<>();
            for (var packet = demuxer.read(); packet != null; packet = demuxer.read()) {
                if (packet.trackId() == track.id()) {
                    video.add(packet);
                }
            }
        }
        packager.join();
        assertNull(failure.get(), () -> "the packager failed: " + failure.get());
        assertTrue(master.contains("#EXT-X-STREAM-INF:"), master);
        var original = Presentations.source(input, TrackKind.VIDEO);
        assertEquals(original.packets().size(), video.size(), "every video packet is read once");
        for (var index = 0; index < video.size(); index++) {
            assertTrue(java.util.Arrays.equals(original.packets().get(index).data(), video.get(index).data()),
                    "packet " + index);
        }
        synchronized (requests) {
            assertTrue(requests.stream().anyMatch(request -> request.contains("_HLS_msn=")
                    && request.contains("_HLS_part=")), "the player asked for parts with blocking reloads: "
                    + requests);
            assertTrue(requests.stream().anyMatch(request -> request.contains("_part")),
                    "the player read parts: " + requests);
        }
    }

    @Test
    @DisplayName("answer the delivery directives as rfc8216bis clause 6.2.5.2 asks")
    void directives() throws Exception {
        var directory = Presentations.directory("ll-directives");
        var playlists = LowLatencyPlaylists.of(PackageOutput.directory(directory));
        assertEquals(404, playlists.request("a.m3u8").status());
        write(playlists, "a.m3u8", """
                #EXTM3U
                #EXT-X-TARGETDURATION:1
                #EXT-X-MEDIA-SEQUENCE:3
                #EXT-X-PART:DURATION=0.2,URI="p1.m4s"
                #EXTINF:1.0,
                s3.m4s
                #EXT-X-PART:DURATION=0.2,URI="p2.m4s"
                """);
        assertEquals("#EXTM3U", Files.readAllLines(directory.resolve("a.m3u8")).getFirst(), "written through");
        assertEquals(200, playlists.request("a.m3u8").status());
        assertEquals(200, playlists.request("a.m3u8?_HLS_msn=3").status());
        assertEquals(200, playlists.request("a.m3u8?_HLS_msn=3&_HLS_part=0").status(), "a part of segment 3");
        assertEquals(200, playlists.request("a.m3u8?_HLS_msn=4&_HLS_part=0").status(), "the open segment's part");
        assertEquals(400, playlists.request("a.m3u8?_HLS_part=1").status(), "a part without a sequence number");
        assertEquals(400, playlists.request("a.m3u8?_HLS_msn=x").status());
        assertEquals(400, playlists.request("a.m3u8?_HLS_msn=6").status(), "more than two segments ahead");
        assertEquals(503, playlists.request("a.m3u8?_HLS_msn=4&_HLS_part=1", Duration.ofMillis(50)).status());
        // a request held until the part is written
        var answer = new AtomicReference<LowLatencyPlaylists.Response>();
        var waiting = Thread.ofPlatform().start(() -> {
            try {
                answer.set(playlists.request("a.m3u8?_HLS_msn=4&_HLS_part=1", Duration.ofSeconds(30)));
            } catch (InterruptedException exception) {
                throw new IllegalStateException(exception);
            }
        });
        Thread.sleep(50);
        assertNull(answer.get(), "held");
        write(playlists, "a.m3u8", """
                #EXTM3U
                #EXT-X-TARGETDURATION:1
                #EXT-X-MEDIA-SEQUENCE:3
                #EXT-X-PART:DURATION=0.2,URI="p1.m4s"
                #EXTINF:1.0,
                s3.m4s
                #EXT-X-PART:DURATION=0.2,URI="p2.m4s"
                #EXT-X-PART:DURATION=0.2,URI="p3.m4s"
                """);
        waiting.join();
        assertEquals(200, answer.get().status());
        assertTrue(answer.get().playlist().orElseThrow().contains("p3.m4s"));
        write(playlists, "a.m3u8", "#EXTM3U\n#EXT-X-TARGETDURATION:1\n#EXTINF:1.0,\ns0.m4s\n#EXT-X-ENDLIST\n");
        assertEquals(200, playlists.request("a.m3u8?_HLS_msn=9").status(), "an ended playlist answers at once");
    }

    @Test
    @DisplayName("stop serving a deleted playlist, as a packager finish taken back by an interrupt deletes it")
    void deleted() throws Exception {
        var directory = Presentations.directory("ll-deleted");
        var playlists = LowLatencyPlaylists.of(PackageOutput.directory(directory));
        var text = "#EXTM3U\n#EXT-X-TARGETDURATION:1\n#EXT-X-MEDIA-SEQUENCE:3\n#EXTINF:1.0,\ns3.m4s\n";
        write(playlists, "a.m3u8", text);
        var answer = new AtomicReference<LowLatencyPlaylists.Response>();
        var waiting = Thread.ofPlatform().start(() -> {
            try {
                answer.set(playlists.request("a.m3u8?_HLS_msn=4", Duration.ofSeconds(30)));
            } catch (InterruptedException exception) {
                throw new IllegalStateException(exception);
            }
        });
        Thread.sleep(50);
        assertNull(answer.get(), "held");
        playlists.delete("a.m3u8");
        waiting.join();
        assertEquals(404, answer.get().status(), "a held request on a deleted playlist");
        assertEquals(404, playlists.request("a.m3u8").status());
        assertTrue(playlists.playlist("a.m3u8").isEmpty());
        assertFalse(Files.exists(directory.resolve("a.m3u8")), "deleted from the output it wraps");
        write(playlists, "a.m3u8", text);
        assertEquals(200, playlists.request("a.m3u8?_HLS_msn=3").status(), "served again once written again");
    }

    private static void write(PackageOutput output, String name, String text) throws IOException, InterruptedException {
        var sink = output.open(name);
        sink.write(ByteBuffer.wrap(text.getBytes(StandardCharsets.UTF_8)));
        sink.finish();
        sink.close();
    }

    @Test
    @DisplayName("reject low latency where it cannot work")
    void rejects() throws IOException {
        var live = PackagingOptions.hlsCmaf().toBuilder().presentation(PackagingOptions.Presentation.EVENT);
        assertThrows(IllegalArgumentException.class, () -> PackagingOptions.hlsCmaf().toBuilder().lowLatency(200_000)
                .build(), "on demand");
        assertThrows(IllegalArgumentException.class, () -> PackagingOptions.hls().toBuilder()
                .presentation(PackagingOptions.Presentation.EVENT).lowLatency(200_000).build(), "transport streams");
        assertThrows(IllegalArgumentException.class, () -> live.lowLatency(0).build());
        assertThrows(IllegalArgumentException.class, () -> live.segmentMicros(1_000_000).lowLatency(2_000_000)
                .build());
        assertThrows(IllegalArgumentException.class, () -> live.lowLatency(200_000).encryption(
                PackagingEncryption.forAes128(new byte[16], "key.bin")).build(), "AES-128 parts");
        assertEquals(200_000, live.noEncryption().lowLatency(200_000).segmentMicros(6_000_000).build().partMicros()
                .orElseThrow());
        // parts shorter than a video frame cannot keep to their target
        var directory = Presentations.directory("ll-short-parts");
        var input = Presentations.video("320x240", "400k", 30, 2);
        var exception = assertThrows(MediaException.Unsupported.class, () -> pack(PackageOutput.directory(directory),
                live.segmentMicros(1_000_000).lowLatency(20_000).build(), input));
        assertTrue(exception.getMessage().contains("part target"), exception.getMessage());
    }

    /**
     * An output that writes to another and keeps each completed file, so that a server answers a request of a file
     * being written (a hinted part) once it is complete.
     */
    private static final class CompletedFiles implements PackageOutput {
        private final PackageOutput output;
        private final Map<String, byte[]> completed = new HashMap<>();

        CompletedFiles(PackageOutput output) {
            this.output = output;
        }

        @Override
        public MediaSink open(String name) throws IOException, InterruptedException {
            var sink = output.open(name);
            var bytes = new ByteArrayOutputStream();
            return new MediaSink() {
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
                public void write(ByteBuffer data) throws IOException, InterruptedException {
                    var copy = new byte[data.remaining()];
                    data.duplicate().get(copy);
                    bytes.writeBytes(copy);
                    sink.write(data);
                }

                @Override
                public void finish() throws IOException, InterruptedException {
                    sink.finish();
                    synchronized (CompletedFiles.this) {
                        completed.put(name, bytes.toByteArray());
                        CompletedFiles.this.notifyAll();
                    }
                }

                @Override
                public void close() throws IOException {
                    sink.close();
                }
            };
        }

        /** Waits until a file is complete. */
        synchronized Optional<byte[]> await(String name, Duration timeout) throws InterruptedException {
            var deadline = System.nanoTime() + timeout.toNanos();
            while (!completed.containsKey(name)) {
                var left = deadline - System.nanoTime();
                if (left <= 0) {
                    return Optional.empty();
                }
                wait(Math.max(1, left / 1_000_000));
            }
            return Optional.of(completed.get(name));
        }
    }
}
