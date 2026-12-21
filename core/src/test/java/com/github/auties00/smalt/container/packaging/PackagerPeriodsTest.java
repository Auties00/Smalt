package com.github.auties00.smalt.container.packaging;

import com.github.auties00.smalt.container.EventMessage;
import com.github.auties00.smalt.container.mp4.Mp4Demuxer;
import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.io.MediaSource;
import com.github.auties00.smalt.testkit.Conformance;
import com.github.auties00.smalt.testkit.Fixtures;
import com.github.auties00.smalt.testkit.Oracle;
import com.github.auties00.smalt.testkit.validate.Validators;
import com.github.auties00.smalt.track.TrackKind;
import java.io.IOException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.w3c.dom.Element;

import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilderFactory;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HexFormat;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Covers the DASH periods, events and preselections of {@link Packager}: multi-period manifests whose boundaries
 * land on the key frames ffprobe lists in the input, every segment listed once and the streams unchanged across
 * them; events listed in the {@code EventStream} of their period, SCTE-35 in the form of the MPEG file format
 * conformance streams' manifests, or carried in band as {@code emsg} boxes {@link Mp4Demuxer} reads back from the
 * segments; and preselections naming the adaptation sets of their audio renditions. Every manifest passes the test
 * kit's DASH validator (the ISO/IEC 23009-1 schema, segment timelines against the segments).
 */
@DisplayName("DASH periods, events and preselections")
class PackagerPeriodsTest {
    private static final String MPD = "urn:mpeg:dash:schema:mpd:2011";

    private static Element manifest(Path file) {
        try {
            var factory = DocumentBuilderFactory.newInstance();
            factory.setNamespaceAware(true);
            factory.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true);
            return factory.newDocumentBuilder().parse(file.toFile()).getDocumentElement();
        } catch (Exception exception) {
            throw new AssertionError("the manifest does not parse", exception);
        }
    }

    private static List<Element> children(Element parent, String name) {
        var result = new ArrayList<Element>();
        for (var node = parent.getFirstChild(); node != null; node = node.getNextSibling()) {
            if (node instanceof Element element && name.equals(element.getLocalName())
                    && MPD.equals(element.getNamespaceURI())) {
                result.add(element);
            }
        }
        return result;
    }

    private static double seconds(String duration) {
        var matcher = Pattern.compile("PT(\\d+(?:\\.\\d+)?)S").matcher(duration);
        assertTrue(matcher.matches(), duration);
        return Double.parseDouble(matcher.group(1));
    }

    /** Returns the presentation times of the key frames ffprobe lists in the video of a file, in seconds. */
    private static List<Double> keyFrames(Path file) throws IOException {
        Oracle.assume(Oracle.Tool.FFPROBE);
        var output = new String(Oracle.run(Oracle.Tool.FFPROBE, Duration.ofMinutes(1), List.of("-v", "error",
                "-select_streams", "v:0", "-show_entries", "packet=pts_time,flags", "-of", "csv=p=0",
                file.toString())), StandardCharsets.UTF_8);
        var times = new ArrayList<Double>();
        for (var line : output.split("\\R")) {
            var fields = line.strip().split(",");
            if (fields.length >= 2 && fields[1].startsWith("K")) {
                times.add(Double.parseDouble(fields[0]));
            }
        }
        return times.stream().sorted().toList();
    }

    private static double firstAtOrAfter(List<Double> times, double time) {
        return times.stream().filter(candidate -> candidate >= time - 1e-9).findFirst().orElseThrow();
    }

    private static Path join(Path directory, String name, List<String> files) throws IOException {
        var out = new ByteArrayOutputStream();
        for (var file : files) {
            out.writeBytes(Presentations.read(directory.resolve(file)));
        }
        var joined = directory.getParent().resolve(directory.getFileName() + "-" + name + ".mp4");
        Files.write(joined, out.toByteArray());
        return joined;
    }

    private static PackagingOptions layout(String mode) {
        var options = switch (mode) {
            case "dash" -> PackagingOptions.dash();
            case "cmaf" -> PackagingOptions.cmaf();
            case "cmaf-byte-ranges" -> PackagingOptions.cmaf().toBuilder().byteRanges(true).build();
            case "dash-event" -> PackagingOptions.dash().toBuilder().presentation(PackagingOptions.Presentation.EVENT)
                    .programDateTime(java.time.Instant.parse("2026-01-01T00:00:00Z")).build();
            default -> throw new IllegalArgumentException(mode);
        };
        return options.toBuilder().segmentMicros(2_000_000).build();
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"dash", "cmaf", "cmaf-byte-ranges", "dash-event"})
    @DisplayName("starts a period at the first key frame after each boundary, every stream cut there")
    void periods(String mode) throws IOException, MediaException, InterruptedException {
        var input = Presentations.video("320x240", "400k", 30, 9);
        var directory = Presentations.directory("periods-" + mode);
        var options = layout(mode).toBuilder().periodStarts(List.of(2_500_000L, 2_700_000L, 5_200_000L)).build();
        Presentations.pack(directory, options, List.of(new Presentations.Input(input, builder -> builder.name("main"))));
        var manifestFile = directory.resolve("manifest.mpd");
        Validators.assertValidDash(manifestFile);
        if (options.hlsEnabled()) {
            Validators.assertValidHls(directory.resolve("master.m3u8"));
        }
        var keys = keyFrames(input);
        // the boundary at 2.7 s falls before the key frame the one at 2.5 s moved to, and starts no period
        var expected = List.of(0.0, firstAtOrAfter(keys, 2.5), firstAtOrAfter(keys, 5.2));
        var mpd = manifest(manifestFile);
        var periods = children(mpd, "Period");
        assertEquals(3, periods.size(), "periods");
        var listed = new LinkedHashSet<String>();
        var lists = new java.util.HashMap<String, List<String>>();
        for (var index = 0; index < periods.size(); index++) {
            var period = periods.get(index);
            var start = seconds(period.getAttribute("start"));
            assertEquals(expected.get(index), start, 1e-6, "start of period " + index);
            for (var set : children(period, "AdaptationSet")) {
                var continuity = children(set, "SupplementalProperty");
                if (index == 0) {
                    assertTrue(continuity.isEmpty(), "the first period continues none");
                } else {
                    assertEquals(1, continuity.size(), "a period continuity descriptor");
                    assertEquals("urn:mpeg:dash:period-continuity:2015", continuity.getFirst().getAttribute("schemeIdUri"));
                    assertEquals(periods.get(index - 1).getAttribute("id"), continuity.getFirst().getAttribute("value"));
                }
                for (var representation : children(set, "Representation")) {
                    var id = representation.getAttribute("id");
                    var addressing = children(representation, "SegmentTemplate").isEmpty()
                            ? children(representation, "SegmentList").getFirst()
                            : children(representation, "SegmentTemplate").getFirst();
                    var timescale = Long.parseLong(addressing.getAttribute("timescale"));
                    var offset = addressing.hasAttribute("presentationTimeOffset")
                            ? Long.parseLong(addressing.getAttribute("presentationTimeOffset")) : 0;
                    assertEquals(Math.round(start * timescale), offset, id + ": presentationTimeOffset");
                    var first = children(children(addressing, "SegmentTimeline").getFirst(), "S").getFirst();
                    var t = Long.parseLong(first.getAttribute("t"));
                    if (set.getAttribute("contentType").equals("video")) {
                        assertEquals(offset, t, id + ": the video of the period starts at its start");
                    } else {
                        // the audio starts with the first frame at or after the period start: 1024 samples at 48 kHz
                        assertTrue(t >= offset && t - offset < timescale * 1024 / 48_000 + 1, id + ": audio at " + t
                                + ", period at " + offset);
                    }
                    var number = Long.parseLong(addressing.hasAttribute("startNumber")
                            ? addressing.getAttribute("startNumber") : "1");
                    var count = 0;
                    for (var s : children(children(addressing, "SegmentTimeline").getFirst(), "S")) {
                        count += 1 + (s.hasAttribute("r") ? Integer.parseInt(s.getAttribute("r")) : 0);
                    }
                    var names = lists.computeIfAbsent(id, ignored -> new ArrayList<>());
                    for (var segment = 0; segment < count; segment++) {
                        var name = children(addressing, "SegmentURL").isEmpty()
                                ? String.format("%s_%05d.m4s", id, number + segment)
                                : children(addressing, "SegmentURL").get(segment).getAttribute("mediaRange");
                        assertTrue(listed.add(id + "/" + name), name + " is listed once");
                        names.add(name);
                    }
                }
            }
        }
        if (!mode.equals("cmaf-byte-ranges")) {
            // the segments of each stream, joined across the periods, hold the input's packets one for one
            for (var stream : List.of("main_video", "main_audio")) {
                var files = new ArrayList<String>();
                files.add(stream + "_init.mp4");
                files.addAll(lists.get(stream));
                try (var directoryFiles = Files.list(directory)) {
                    var written = directoryFiles.map(path -> path.getFileName().toString())
                            .filter(name -> name.startsWith(stream + "_") && name.endsWith(".m4s")).count();
                    assertEquals(written, lists.get(stream).size(), stream + ": every segment written is listed");
                }
                var joined = join(directory, stream, files);
                var kind = stream.endsWith("video") ? TrackKind.VIDEO : TrackKind.AUDIO;
                var original = Presentations.source(input, kind);
                var read = Presentations.source(joined, kind);
                Presentations.assertSamePackets(stream, original, read, read.startMicros() - original.startMicros(),
                        true);
                assertEquals(original.packets().size(), Presentations.packets(joined),
                        stream + ": the packets ffprobe reads in the joined segments");
            }
        }
    }

    @Test
    @DisplayName("starts a period at a key frame while the HLS segment before it waits on an earlier one")
    void periodWhileHeld() throws IOException, MediaException, InterruptedException {
        // key frames at 0 to 3 s and from 5 s on, three-second segments under a three-second target
        var input = Fixtures.ffmpeg("mp4", List.of("-f", "lavfi", "-i",
                "testsrc2=size=160x120:rate=30:duration=10"), List.of("-c:v", "libx264", "-b:v", "150k", "-g", "300",
                "-keyint_min", "300", "-sc_threshold", "0", "-bf", "0", "-force_key_frames", "0,1,2,3,5,6,7,8,9"));
        var directory = Presentations.directory("periods-held");
        var options = layout("cmaf").toBuilder().segmentMicros(3_000_000).targetDuration(3)
                .periodStarts(List.of(1_500_000L)).build();
        Presentations.pack(directory, options, List.of(new Presentations.Input(input, builder -> builder.name("main"))));
        Validators.assertValidDash(directory.resolve("manifest.mpd"));
        Validators.assertValidHls(directory.resolve("master.m3u8"));
        var periods = children(manifest(directory.resolve("manifest.mpd")), "Period");
        assertEquals(2, periods.size(), "periods");
        assertEquals(2.0, seconds(periods.get(1).getAttribute("start")), 1e-6, "the key frame at 2 s starts one");
        // the key frame at 1 s waited to learn where the segment ends; the boundary at the key frame at 2 s ends it
        // there, and the segment from 2 s runs to 5 s, within the target plus half a second
        var playlist = Presentations.text(directory.resolve("main_video.m3u8"));
        var matcher = Pattern.compile("#EXTINF:([0-9.]+),").matcher(playlist);
        var durations = new ArrayList<String>();
        while (matcher.find()) {
            durations.add(matcher.group(1));
        }
        assertEquals(List.of("2.000000", "3.000000", "3.000000", "2.000000"), durations, playlist);
        assertTrue(playlist.contains("#EXT-X-TARGETDURATION:3\n"), playlist);
    }

    @Test
    @DisplayName("lists the events of the manifest in the EventStream of their period")
    void manifestEvents() throws IOException, MediaException, InterruptedException {
        var input = Presentations.video("320x240", "400k", 30, 8);
        var directory = Presentations.directory("periods-events");
        var splice = HexFormat.of().parseHex("fc302500000000000000fff014056b0737427fefff18d29320fe000dbba0000000000000"
                + "630264f0");
        var events = List.of(
                EventMessage.of("urn:mpeg:dash:event:callback:2015", "1", 1000, 1000, 1000, 0,
                        "https://example.com/beacon?a=1&b=<2>".getBytes(StandardCharsets.UTF_8)),
                EventMessage.of("urn:scte:scte35:2013:bin", "", 90_000, 90_000 * 4, 90_000 * 30, 7, splice),
                EventMessage.of("urn:mpeg:dash:event:callback:2015", "1", 1000, 6500, EventMessage.UNKNOWN_DURATION,
                        1, "fin\r".getBytes(StandardCharsets.UTF_8)));
        var options = layout("dash").toBuilder().periodStarts(List.of(3_000_000L)).events(events).build();
        Presentations.pack(directory, options, List.of(new Presentations.Input(input, builder -> builder.name("main"))));
        var manifestFile = directory.resolve("manifest.mpd");
        Validators.assertValidDash(manifestFile);
        var periods = children(manifest(manifestFile), "Period");
        assertEquals(2, periods.size());
        var start = seconds(periods.get(1).getAttribute("start"));
        assertEquals(firstAtOrAfter(keyFrames(input), 3.0), start, 1e-6);
        // the first period: the beacon at 1 s, its message as text
        var first = children(periods.getFirst(), "EventStream");
        assertEquals(1, first.size());
        assertEquals("urn:mpeg:dash:event:callback:2015", first.getFirst().getAttribute("schemeIdUri"));
        assertEquals("1", first.getFirst().getAttribute("value"));
        assertEquals("1000", first.getFirst().getAttribute("timescale"));
        var beacon = children(first.getFirst(), "Event").getFirst();
        assertEquals("1000", beacon.getAttribute("presentationTime"));
        assertEquals("1000", beacon.getAttribute("duration"));
        assertEquals("0", beacon.getAttribute("id"));
        assertEquals("https://example.com/beacon?a=1&b=<2>", beacon.getTextContent());
        // the second period: the splice at 4 s and the beacon at 6.5 s, timed from the period start
        var second = children(periods.get(1), "EventStream");
        assertEquals(2, second.size());
        var scte = second.stream().filter(stream -> stream.getAttribute("schemeIdUri").startsWith("urn:scte"))
                .findFirst().orElseThrow();
        assertEquals("urn:scte:scte35:2014:xml+bin", scte.getAttribute("schemeIdUri"));
        var spliceEvent = children(scte, "Event").getFirst();
        assertEquals(Math.round((4.0 - start) * 90_000), Long.parseLong(spliceEvent.getAttribute("presentationTime")));
        assertEquals("2700000", spliceEvent.getAttribute("duration"));
        assertEquals("7", spliceEvent.getAttribute("id"));
        // the form of the SCTE-35 events of the MPEG file format conformance manifests
        var reference = referenceSignal();
        var signal = (Element) spliceEvent.getElementsByTagNameNS(reference.getNamespaceURI(), "Signal").item(0);
        assertNotNull(signal, "a Signal element of " + reference.getNamespaceURI());
        var binary = (Element) signal.getElementsByTagNameNS(reference.getNamespaceURI(), "Binary").item(0);
        assertNotNull(binary);
        assertArrayEquals(splice, Base64.getDecoder().decode(binary.getTextContent().strip()));
        var beacons = second.stream().filter(stream -> !stream.getAttribute("schemeIdUri").startsWith("urn:scte"))
                .findFirst().orElseThrow();
        var last = children(beacons, "Event").getFirst();
        assertEquals(Math.round((6.5 - start) * 1000), Long.parseLong(last.getAttribute("presentationTime")));
        assertFalse(last.hasAttribute("duration"), "an unknown duration is left out");
        assertEquals("fin\r", last.getTextContent(), "a carriage return survives the XML parse");
        // Smalt's DASH demuxer reads the events back as they were given
        try (var demuxer = Presentations.dash(manifestFile)) {
            assertEquals(events, demuxer.eventMessages());
        }
    }

    /** Returns the Signal element of the first SCTE-35 event of the MPEG file format conformance manifest. */
    private static Element referenceSignal() {
        try {
            var text = Files.readString(Conformance.vector("mpegff-out_avail_track.mpd"), StandardCharsets.UTF_8);
            var factory = DocumentBuilderFactory.newInstance();
            factory.setNamespaceAware(true);
            var root = factory.newDocumentBuilder().parse(new ByteArrayInputStream(text.getBytes(
                    StandardCharsets.UTF_8))).getDocumentElement();
            assertEquals("urn:scte:scte35:2014:xml+bin", root.getAttribute("schemeIdUri"));
            var signal = (Element) root.getElementsByTagNameNS("*", "Signal").item(0);
            assertEquals("Binary", ((Element) signal.getElementsByTagNameNS("*", "Binary").item(0)).getLocalName());
            return signal;
        } catch (Exception exception) {
            throw new AssertionError(exception);
        }
    }

    @Test
    @DisplayName("rejects message data a manifest cannot hold, and settings that do not fit")
    void rejects() {
        var binary = EventMessage.of("urn:example", "", 1000, 0, 0, 0, new byte[]{0, 1, (byte) 0xFF});
        assertThrows(IllegalArgumentException.class, () -> PackagingOptions.dash().toBuilder().events(List.of(binary))
                .build());
        assertEquals(List.of(binary), PackagingOptions.dash().toBuilder().events(List.of(binary))
                .eventDelivery(PackagingOptions.EventDelivery.IN_BAND).build().events());
        assertThrows(IllegalArgumentException.class, () -> PackagingOptions.hls().toBuilder().events(List.of(binary))
                .eventDelivery(PackagingOptions.EventDelivery.IN_BAND).build());
        assertThrows(IllegalArgumentException.class, () -> PackagingOptions.hlsCmaf().toBuilder()
                .events(List.of(EventMessage.of("urn:x", "", 1, 0, 0, 0, new byte[0]))).build());
        assertThrows(IllegalArgumentException.class, () -> PackagingOptions.dash().toBuilder()
                .periodStarts(List.of(2_000_000L, 2_000_000L)).build());
        assertThrows(IllegalArgumentException.class, () -> PackagingOptions.dash().toBuilder()
                .periodStarts(List.of(0L)).build());
        assertThrows(IllegalArgumentException.class, () -> PackagingOptions.dashOnDemand().toBuilder()
                .periodStarts(List.of(1_000_000L)).build());
        assertThrows(IllegalArgumentException.class, () -> PackagingOptions.hlsCmaf().toBuilder()
                .periodStarts(List.of(1_000_000L)).build());
        assertThrows(IllegalArgumentException.class, () -> PackagingOptions.dash().toBuilder()
                .preselections(List.of(Preselection.of("a", List.of("x")), Preselection.of("a", List.of("y"))))
                .build());
        assertThrows(IllegalArgumentException.class, () -> Preselection.of("a b", List.of("x")));
        assertThrows(IllegalArgumentException.class, () -> Preselection.of("a", List.of()));
        assertThrows(IllegalArgumentException.class, () -> Preselection.of("a", List.of("x", "x")));
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"video", "audio-only"})
    @DisplayName("carries in-band events in the segments of the video, or of the audio without video")
    void inbandEvents(String content) throws IOException, MediaException, InterruptedException {
        var input = content.equals("video") ? Presentations.video("320x240", "400k", 30, 6)
                : Presentations.audio(440, "eng");
        var directory = Presentations.directory("inband-" + content);
        var events = List.of(
                EventMessage.of("urn:scte:scte35:2013:bin", "", 90_000, 90_000 * 3, 90_000, 1, new byte[]{1, 2, 3}),
                EventMessage.of("https://aomedia.org/emsg/ID3", "", 1000, 4500, 500, 2, new byte[]{'I', 'D', '3'}));
        var options = layout("dash").toBuilder().events(events).eventDelivery(PackagingOptions.EventDelivery.IN_BAND)
                .build();
        Presentations.pack(directory, options, List.of(new Presentations.Input(input, builder -> builder.name("main"))));
        var manifestFile = directory.resolve("manifest.mpd");
        Validators.assertValidDash(manifestFile);
        var carrier = content.equals("video") ? "main_video" : "main_audio";
        for (var set : children(children(manifest(manifestFile), "Period").getFirst(), "AdaptationSet")) {
            var inband = children(set, "InbandEventStream").stream().map(element -> element.getAttribute("schemeIdUri"))
                    .toList();
            var carries = children(set, "Representation").getFirst().getAttribute("id").equals(carrier);
            assertEquals(carries ? List.of("urn:scte:scte35:2013:bin", "https://aomedia.org/emsg/ID3") : List.of(),
                    inband, set.getAttribute("contentType"));
        }
        var files = new ArrayList<String>();
        files.add(carrier + "_init.mp4");
        try (var listing = Files.list(directory)) {
            listing.map(path -> path.getFileName().toString()).filter(name -> name.startsWith(carrier + "_")
                    && name.endsWith(".m4s")).sorted().forEach(files::add);
        }
        var joined = join(directory, carrier, files);
        try (var source = MediaSource.of(joined); var demuxer = new Mp4Demuxer(source)) {
            while (demuxer.read() != null) {
                // the events of every fragment are read with it
            }
            assertEquals(events, demuxer.eventMessages());
        }
        try (var demuxer = Presentations.dash(manifestFile)) {
            while (demuxer.read() != null) {
                // the in-band events of every segment are read with it
            }
            assertEquals(events, demuxer.eventMessages(), "the events Smalt's DASH demuxer reads");
        }
        // each event opens the segment its time falls in
        for (var event : events) {
            var holders = 0;
            for (var name : files.subList(1, files.size())) {
                if (contains(Presentations.read(directory.resolve(name)), event.toBox())) {
                    holders++;
                }
            }
            assertEquals(1, holders, "event " + event.id() + " is in one segment");
        }
    }

    private static boolean contains(byte[] data, byte[] part) {
        outer:
        for (var index = 0; index + part.length <= data.length; index++) {
            for (var at = 0; at < part.length; at++) {
                if (data[index + at] != part[at]) {
                    continue outer;
                }
            }
            return true;
        }
        return false;
    }

    @Test
    @DisplayName("adds events as a live presentation goes, in the manifest and in band")
    void liveEvents() throws IOException, MediaException, InterruptedException {
        var input = Presentations.video("320x240", "400k", 30, 6);
        var video = Presentations.source(input, TrackKind.VIDEO);
        for (var delivery : PackagingOptions.EventDelivery.values()) {
            var directory = Presentations.directory("live-events-" + delivery);
            var rendition = Rendition.builder(List.of(video.track())).name("cam").build();
            var event = EventMessage.of("urn:mpeg:dash:event:callback:2015", "1", 1000, 4000, 100, 9,
                    "now".getBytes(StandardCharsets.UTF_8));
            try (var writer = Packager.open(List.of(rendition), PackageOutput.directory(directory),
                    PackagingOptions.dash().toBuilder().segmentMicros(1_000_000).eventDelivery(delivery)
                            .presentation(PackagingOptions.Presentation.LIVE)
                            .programDateTime(java.time.Instant.parse("2026-01-01T00:00:00Z")).build())) {
                for (var index = 0; index < video.packets().size(); index++) {
                    writer.writePacket("cam", video.packets().get(index));
                    if (index == 60) {
                        writer.writeEvent(event);
                    }
                }
                writer.finish();
            }
            var manifestFile = directory.resolve("manifest.mpd");
            Validators.assertValidDash(manifestFile);
            var period = children(manifest(manifestFile), "Period").getFirst();
            if (delivery == PackagingOptions.EventDelivery.MANIFEST) {
                var stream = children(period, "EventStream").getFirst();
                assertEquals("now", children(stream, "Event").getFirst().getTextContent());
            } else {
                var set = children(period, "AdaptationSet").getFirst();
                assertEquals("urn:mpeg:dash:event:callback:2015", children(set, "InbandEventStream").getFirst()
                        .getAttribute("schemeIdUri"));
                var found = false;
                try (var listing = Files.list(directory)) {
                    for (var file : listing.filter(path -> path.toString().endsWith(".m4s")).toList()) {
                        found |= contains(Presentations.read(file), event.toBox());
                    }
                }
                assertTrue(found, "a segment carries the event");
            }
        }
    }

    @Test
    @DisplayName("lists a preselection of audio renditions in every period")
    void preselections() throws IOException, MediaException, InterruptedException {
        var video = Presentations.video("320x240", "400k", 30, 6);
        var english = Presentations.audio(440, "eng");
        var commentary = Presentations.audio(660, "eng");
        var directory = Presentations.directory("preselections");
        var options = layout("dash").toBuilder().periodStarts(List.of(3_000_000L))
                .preselections(List.of(Preselection.of("1", List.of("main", "commentary")).withLanguage("en")
                        .withLabel("Main & commentary"))).build();
        Presentations.pack(directory, options, List.of(
                new Presentations.Input(video, builder -> builder.name("video")),
                new Presentations.Input(english, builder -> builder.kind(Rendition.Kind.AUDIO).name("main")
                        .label("Main")),
                new Presentations.Input(commentary, builder -> builder.kind(Rendition.Kind.AUDIO).name("commentary")
                        .label("Commentary"))));
        var manifestFile = directory.resolve("manifest.mpd");
        Validators.assertValidDash(manifestFile);
        var periods = children(manifest(manifestFile), "Period");
        assertEquals(2, periods.size());
        for (var period : periods) {
            var ids = new java.util.HashMap<String, String>();
            for (var set : children(period, "AdaptationSet")) {
                ids.put(children(set, "Representation").getFirst().getAttribute("id"), set.getAttribute("id"));
            }
            var preselection = children(period, "Preselection");
            assertEquals(1, preselection.size());
            assertEquals("1", preselection.getFirst().getAttribute("id"));
            assertEquals(ids.get("main_audio") + " " + ids.get("commentary_audio"),
                    preselection.getFirst().getAttribute("preselectionComponents"));
            assertEquals("en", preselection.getFirst().getAttribute("lang"));
            assertEquals("mp4a.40.2", preselection.getFirst().getAttribute("codecs"));
            assertEquals("Main & commentary", children(preselection.getFirst(), "Label").getFirst().getTextContent());
        }
        assertThrows(IllegalArgumentException.class, () -> Presentations.pack(Presentations.directory("preselection-bad"),
                layout("dash").toBuilder().preselections(List.of(Preselection.of("1", List.of("nobody")))).build(),
                List.of(new Presentations.Input(video, builder -> builder.name("video")))));
    }
}
