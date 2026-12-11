package com.github.auties00.smalt.container.dash;

import com.github.auties00.smalt.MediaLimits;
import com.github.auties00.smalt.container.ContainerProbe;
import com.github.auties00.smalt.container.DecryptionKeys;
import com.github.auties00.smalt.container.DemuxerOptions;
import com.github.auties00.smalt.container.ThirdPartyDemux;
import com.github.auties00.smalt.container.internal.SegmentSource;
import com.github.auties00.smalt.container.mp4.Mp4Demuxer;
import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.io.DataReferenceResolver;
import com.github.auties00.smalt.io.MediaSource;
import com.github.auties00.smalt.testkit.Conformance;
import com.github.auties00.smalt.testkit.Scratch;
import com.github.auties00.smalt.testkit.container.PresentationSamples;
import com.github.auties00.smalt.track.Codec;
import com.github.auties00.smalt.track.Packet;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Reads the parts of DASH manifests that choose and locate segments: representation selection and preferred
 * languages over Axinom's multi-key ladder (its adaptation set switching linking its SD and HD video), essential
 * properties, the segment sequences of a CTA WAVE chunked stream addressed by {@code $SubNumber$}, alternative base
 * URLs, and remote elements ({@code xlink:href}). Each stream read is compared with its segments joined and read as
 * one fragmented MP4 file, which ffprobe agrees with.
 */
@DisplayName("DASH manifest features")
class DashManifestFeaturesTest {
    private static byte[] bytes(Path file) {
        try {
            return Files.readAllBytes(file);
        } catch (IOException exception) {
            throw new UncheckedIOException(exception);
        }
    }

    private static List<Packet> packets(DashDemuxer demuxer) throws IOException, InterruptedException {
        var packets = new ArrayList<Packet>();
        for (var packet = demuxer.read(); packet != null; packet = demuxer.read()) {
            packets.add(packet);
        }
        return packets;
    }

    /** Reads files joined as one fragmented MP4 file. */
    private static List<Packet> joined(DataReferenceResolver resolver, DemuxerOptions options, List<String> names)
            throws IOException, InterruptedException {
        var parts = names.stream().map(SegmentSource.Part::of).toList();
        try (var source = new SegmentSource(parts, resolver, MediaLimits.DEFAULT);
             var demuxer = new Mp4Demuxer(source, options)) {
            return ContainerProbe.demuxAll(demuxer).order();
        }
    }

    /**
     * {@return the length of a period that holds the video segments of the template presentation, half a second each,
     * as an xs:duration}
     *
     * @param files its files
     */
    private static String videoLength(Map<String, byte[]> files) {
        var count = 0;
        while (files.containsKey(String.format("clip_video_%05d.m4s", count + 1))) {
            count++;
        }
        assertTrue(count >= 2, "segments " + count);
        return "PT" + (count * 500 - 250) / 1000 + "." + String.format("%03d", (count * 500 - 250) % 1000) + "S";
    }

    private static void assertSame(List<Packet> expected, List<Packet> actual, String label) {
        assertEquals(expected.size(), actual.size(), label + " packet count");
        for (var index = 0; index < expected.size(); index++) {
            assertArrayEquals(expected.get(index).data(), actual.get(index).data(), label + " packet " + index);
            assertEquals(expected.get(index).pts(), actual.get(index).pts(), label + " packet " + index);
            assertEquals(expected.get(index).dts(), actual.get(index).dts(), label + " packet " + index);
        }
    }

    @Nested
    @DisplayName("representation selection")
    class Selection {
        private static final String STREAM = "axinom-MultiKey-Dash_h264_1080p_cenc-";

        /** The resolver of Axinom's multi-key stream, recording every file it opens. */
        private DataReferenceResolver resolver(Set<String> requested) {
            return reference -> {
                requested.add(reference.location());
                var name = STREAM + reference.location();
                return Conformance.listed(name) ? Optional.of(MediaSource.of(Conformance.vector(name)))
                        : Optional.empty();
            };
        }

        /** Returns the content keys Axinom publishes for the stream. */
        private DecryptionKeys keys() {
            var text = new String(bytes(Conformance.vector(
                    "axinom-ContentKeys-Axinom-Encoding-Dash-Hls-H264-protected-MultiKey.txt")),
                    StandardCharsets.UTF_8);
            var matcher = Pattern.compile("Key ID: ([0-9a-f-]{36})\\s+Content Key: (\\S+)").matcher(text);
            var keys = new LinkedHashMap<String, String>();
            while (matcher.find()) {
                keys.put(matcher.group(1).replace("-", ""), HexFormat.of().formatHex(Base64.getDecoder()
                        .decode(matcher.group(2))));
            }
            assertEquals(3, keys.size(), "the three content keys");
            return DecryptionKeys.ofHex(keys);
        }

        /** The manifest cut to its first twelve seconds, the three segments of each representation hosted. */
        private String manifest() {
            var text = new String(bytes(Conformance.vector(STREAM + "manifest.mpd")), StandardCharsets.UTF_8);
            assertTrue(text.contains("mediaPresentationDuration=\"PT734.1666870117188S\""));
            return text.replace("mediaPresentationDuration=\"PT734.1666870117188S\"",
                    "mediaPresentationDuration=\"PT12S\"");
        }

        private DashDemuxer open(DashDemuxerOptions dashOptions, Set<String> requested) throws IOException,
                InterruptedException {
            var options = DemuxerOptions.builder().dataReferences(resolver(requested)).decryptionKeys(keys()).build();
            return new DashDemuxer(MediaSource.of(manifest().getBytes(StandardCharsets.UTF_8)), options, dashOptions);
        }

        private List<Packet> representation(String name, Set<String> requested) throws IOException,
                InterruptedException {
            var files = new ArrayList<String>();
            files.add(name + "_init.mp4");
            for (var number = 1; number <= 3; number++) {
                files.add(name + "_" + number + ".m4s");
            }
            return joined(resolver(requested), DemuxerOptions.builder().decryptionKeys(keys()).build(), files);
        }

        @Test
        @DisplayName("reads the lowest video of the linked SD and HD sets, and the English audio and subtitles")
        void lowest() throws IOException, InterruptedException {
            var requested = ConcurrentHashMap.<String>newKeySet();
            var dashOptions = DashDemuxerOptions.builder()
                    .representationSelector(DashDemuxerOptions.RepresentationSelector.lowestBandwidth())
                    .preferredLanguages(List.of("en")).build();
            try (var demuxer = open(dashOptions, requested)) {
                assertEquals(11, demuxer.representations().size());
                var video = demuxer.representations().stream().filter(r -> r.id().equals("10")).findFirst()
                        .orElseThrow();
                assertEquals("video", video.contentType());
                assertEquals(2701690, video.bandwidth());
                assertEquals(1280, video.width().orElseThrow());
                assertEquals(24.0, video.frameRate().orElseThrow());
                assertEquals(Optional.of("7"), video.adaptationSetId());
                assertEquals(List.of("avc1.64001f"), video.codecs());
                assertEquals(List.of(Codec.AAC, Codec.WEBVTT, Codec.H264), demuxer.tracks().stream()
                        .map(track -> track.codec()).toList());
                var all = packets(demuxer);
                var expectedVideo = representation("video-H264-288-400k", ConcurrentHashMap.newKeySet());
                assertSame(expectedVideo, all.stream().filter(packet -> packet.trackId() == 3).toList(), "video");
                var expectedAudio = representation("audio-en", ConcurrentHashMap.newKeySet());
                assertSame(expectedAudio, all.stream().filter(packet -> packet.trackId() == 1).toList(), "audio");
            }
            assertTrue(requested.stream().noneMatch(name -> name.contains("audio-de") || name.contains("subtitle-fr")
                    || name.contains("720") || name.contains("360")), requested.toString());
        }

        @Test
        @DisplayName("chooses across linked adaptation sets the highest bandwidth under a limit")
        void bandwidthLimit() throws IOException, InterruptedException {
            var dashOptions = DashDemuxerOptions.builder()
                    .representationSelector(DashDemuxerOptions.RepresentationSelector.bandwidthAtMost(3_000_000))
                    .preferredLanguages(List.of("de", "en")).build();
            var requested = ConcurrentHashMap.<String>newKeySet();
            // German is preferred but only the subtitles have it: the English audio is read, the German subtitles
            // would be, and they are not hosted
            assertThrows(MediaException.Unsupported.class, () -> open(dashOptions, requested).close());
            assertTrue(requested.contains("subtitle-de_init.mp4"), requested.toString());
            var english = dashOptions.toBuilder().preferredLanguages(List.of("en")).build();
            try (var demuxer = open(english, ConcurrentHashMap.newKeySet())) {
                var video = packets(demuxer).stream().filter(packet -> packet.trackId() == 3).toList();
                assertSame(representation("video-H264-720-2100k", ConcurrentHashMap.newKeySet()), video, "720p video");
            }
        }

        @Test
        @DisplayName("rejects a selector that returns a representation it was not offered")
        void foreignSelection() {
            var foreign = new DashRepresentation(Optional.empty(), Optional.empty(), "x", "video", "video/mp4",
                    List.of(), 1, java.util.OptionalInt.empty(), java.util.OptionalInt.empty(),
                    java.util.OptionalDouble.empty(), Optional.empty(), List.of());
            var dashOptions = DashDemuxerOptions.builder().representationSelector(representations -> foreign)
                    .preferredLanguages(List.of("en")).build();
            assertThrows(IllegalStateException.class, () -> open(dashOptions, ConcurrentHashMap.newKeySet()));
        }

        @Test
        @DisplayName("reads adaptation sets with the colour description property, but not with an unknown one")
        void essentialProperties() throws IOException, InterruptedException {
            var sample = PresentationSamples.of("dash-template", Long.MAX_VALUE);
            var files = new LinkedHashMap<>(sample.files());
            var manifest = """
                    <?xml version="1.0"?>
                    <MPD xmlns="urn:mpeg:dash:schema:mpd:2011" type="static" mediaPresentationDuration="%s">
                      <Period>
                        <AdaptationSet mimeType="video/mp4" contentType="video">
                          <EssentialProperty schemeIdUri="urn:mpeg:mpegB:cicp:ColourPrimaries" value="1"/>
                          <EssentialProperty schemeIdUri="urn:mpeg:mpegB:cicp:TransferCharacteristics" value="1"/>
                          <SegmentTemplate timescale="15360" initialization="clip_video_init.mp4"
                              media="clip_video_$Number%%05d$.m4s" duration="7680"/>
                          <Representation id="v" bandwidth="1"/>
                          <Representation id="w" bandwidth="2">
                            <EssentialProperty schemeIdUri="urn:example:needs-something"/>
                          </Representation>
                        </AdaptationSet>
                        <AdaptationSet mimeType="video/mp4">
                          <EssentialProperty schemeIdUri="http://dashif.org/guidelines/trickmode" value="1"/>
                          <Representation id="t" bandwidth="1"><BaseURL>missing.mp4</BaseURL></Representation>
                        </AdaptationSet>
                      </Period>
                    </MPD>
                    """.formatted(videoLength(files));
            DataReferenceResolver resolver = reference -> Optional.ofNullable(files.get(reference.location()))
                    .map(MediaSource::of);
            try (var demuxer = new DashDemuxer(MediaSource.of(manifest.getBytes(StandardCharsets.UTF_8)),
                    DemuxerOptions.builder().dataReferences(resolver).build())) {
                assertEquals(List.of("v"), demuxer.representations().stream().map(DashRepresentation::id).toList());
                assertEquals(1, demuxer.tracks().size());
                var segments = new ArrayList<String>();
                segments.add("clip_video_init.mp4");
                for (var index = 1; files.containsKey(String.format("clip_video_%05d.m4s", index)); index++) {
                    segments.add(String.format("clip_video_%05d.m4s", index));
                }
                assertSame(joined(resolver, DemuxerOptions.defaults(), segments), packets(demuxer), "video");
            }
        }
    }

    @Nested
    @DisplayName("segment locations")
    class Locations {
        private static final String WAVE = "cta-wave-cfhd-chunked-";

        @Test
        @DisplayName("reads the segment sequences of CTA WAVE's chunked stream by $Time$ and $SubNumber$ from 1")
        void subNumber() throws Exception {
            var text = new String(bytes(Conformance.vector(WAVE + "stream.mpd")), StandardCharsets.UTF_8);
            assertTrue(text.contains("media=\"1/$Time$_$SubNumber$.m4s\""), text);
            assertTrue(text.contains("<S t=\"0\" d=\"25600\" k=\"5\" r=\"14\"/>"), text);
            // the first two segment sequences, four seconds, are hosted
            var cut = text.replace("<Period duration=\"PT0H0M30.000S\">", "<Period duration=\"PT4S\">")
                    .replace("mediaPresentationDuration=\"PT0H0M30.000S\"", "mediaPresentationDuration=\"PT4S\"");
            var requested = new ArrayList<String>();
            DataReferenceResolver resolver = reference -> {
                requested.add(reference.location());
                var name = WAVE + reference.location().replace('/', '-');
                return Conformance.listed(name) ? Optional.of(MediaSource.of(Conformance.vector(name)))
                        : Optional.empty();
            };
            var files = new ArrayList<String>();
            files.add("1/init.mp4");
            for (var time : List.of(0, 25600)) {
                for (var sub = 1; sub <= 5; sub++) {
                    files.add("1/" + time + "_" + sub + ".m4s");
                }
            }
            try (var demuxer = new DashDemuxer(MediaSource.of(cut.getBytes(StandardCharsets.UTF_8)),
                    DemuxerOptions.builder().dataReferences(resolver).build())) {
                assertEquals(files, requested.stream().distinct().toList());
                assertSame(joined(resolver, DemuxerOptions.defaults(), files), packets(demuxer), "video");
            }
            // the joined segments read as ffprobe reads them
            var out = new ByteArrayOutputStream();
            for (var file : files) {
                out.writeBytes(bytes(Conformance.vector(WAVE + file.replace('/', '-'))));
            }
            var joined = Scratch.directory("dash-features").resolve("wave-chunked.mp4");
            try {
                Files.write(joined, out.toByteArray());
            } catch (IOException exception) {
                throw new UncheckedIOException(exception);
            }
            ThirdPartyDemux.assertMatchesFfprobe(joined, Mp4Demuxer::new, ThirdPartyDemux.Options.DEFAULT);
        }

        /** The video segments of the template presentation, with their names. */
        private List<String> videoFiles(Map<String, byte[]> files) {
            var names = new ArrayList<String>();
            names.add("clip_video_init.mp4");
            for (var index = 1; files.containsKey(String.format("clip_video_%05d.m4s", index)); index++) {
                names.add(String.format("clip_video_%05d.m4s", index));
            }
            return names;
        }

        private String videoManifest(Map<String, byte[]> files, String mpdBase, String periodAttributes,
                                     String periodBase) {
            return """
                    <?xml version="1.0"?>
                    <MPD xmlns="urn:mpeg:dash:schema:mpd:2011" xmlns:xlink="http://www.w3.org/1999/xlink" \
                    type="static" mediaPresentationDuration="%s">%s
                      <Period %s>%s
                        <AdaptationSet mimeType="video/mp4" contentType="video">
                          <SegmentTemplate timescale="15360" initialization="clip_video_init.mp4"
                              media="clip_video_$Number%%05d$.m4s" duration="7680"/>
                          <Representation id="v" bandwidth="1"/>
                        </AdaptationSet>
                      </Period>
                    </MPD>
                    """.formatted(videoLength(files), mpdBase, periodAttributes, periodBase);
        }

        @Test
        @DisplayName("reads a segment from the next base URL when the first cannot be resolved or fails")
        void baseUrlFailover() throws IOException, InterruptedException {
            var sample = PresentationSamples.of("dash-template", Long.MAX_VALUE);
            var files = new LinkedHashMap<String, byte[]>();
            for (var entry : sample.files().entrySet()) {
                files.put("https://mirror.example/live/media/" + entry.getKey(), entry.getValue());
            }
            var requested = new ArrayList<String>();
            DataReferenceResolver resolver = reference -> {
                requested.add(reference.location());
                if (reference.location().startsWith("https://down.example/")) {
                    throw new IOException("connection refused");
                }
                return Optional.ofNullable(files.get(reference.location())).map(MediaSource::of);
            };
            // two servers, each with the period's path below it: the down server, an unknown path, then the mirror
            var manifest = videoManifest(sample.files(), "<BaseURL>https://down.example/live/</BaseURL>"
                    + "<BaseURL>https://mirror.example/live/</BaseURL>", "", "<BaseURL>missing/</BaseURL>"
                    + "<BaseURL>media/</BaseURL>");
            var expected = joined(reference -> Optional.ofNullable(files.get(reference.location()))
                    .map(MediaSource::of), DemuxerOptions.defaults(), videoFiles(sample.files()).stream()
                    .map(name -> "https://mirror.example/live/media/" + name).toList());
            try (var demuxer = new DashDemuxer(MediaSource.of(manifest.getBytes(StandardCharsets.UTF_8)),
                    DemuxerOptions.builder().dataReferences(resolver).build())) {
                assertSame(expected, packets(demuxer), "video");
            }
            assertEquals(List.of("https://down.example/live/missing/clip_video_init.mp4",
                    "https://mirror.example/live/missing/clip_video_init.mp4",
                    "https://down.example/live/media/clip_video_init.mp4",
                    "https://mirror.example/live/media/clip_video_init.mp4"), requested.subList(0, 4));
            // the location that served a segment is tried first for the next
            assertTrue(requested.stream().skip(4).allMatch(location -> location.startsWith(
                    "https://mirror.example/live/media/")), requested.toString());
        }

        @Test
        @DisplayName("resolves remote periods, adaptation sets and event streams, and removes links to nothing")
        void xlink() throws IOException, InterruptedException {
            var sample = PresentationSamples.of("dash-template", Long.MAX_VALUE);
            var files = new LinkedHashMap<String, byte[]>(sample.files());
            // a remote period entity of two periods, the second with a remote adaptation set and a link to nothing
            files.put("remote/periods.xml", """
                    <?xml version="1.0" encoding="UTF-8"?>
                    <Period id="a" duration="%1$s">
                      <EventStream xlink:href="events.xml"/>
                      <AdaptationSet mimeType="video/mp4" contentType="video">
                        <SegmentTemplate timescale="15360" initialization="clip_video_init.mp4"
                            media="clip_video_$Number%%05d$.m4s" duration="7680"/>
                        <Representation id="v" bandwidth="1"/>
                      </AdaptationSet>
                      <AdaptationSet xlink:href="urn:mpeg:dash:resolve-to-zero:2013"/>
                      <AdaptationSet xlink:href="unresolvable.xml" xlink:actuate="onRequest"/>
                    </Period>
                    <Period id="b" duration="%1$s">
                      <AdaptationSet xlink:href="remote/set.xml" xlink:actuate="onLoad"/>
                    </Period>
                    """.formatted(videoLength(sample.files())).getBytes(StandardCharsets.UTF_8));
            files.put("remote/set.xml", """
                    <AdaptationSet mimeType="video/mp4" contentType="video" id="linked">
                      <SegmentTemplate timescale="15360" initialization="clip_video_init.mp4"
                          media="clip_video_$Number%05d$.m4s" duration="7680"/>
                      <Representation id="w" bandwidth="1"/>
                    </AdaptationSet>
                    """.getBytes(StandardCharsets.UTF_8));
            files.put("events.xml", """
                    <EventStream schemeIdUri="urn:example:events" timescale="1000">
                      <Event presentationTime="500" duration="100" id="7">hello</Event>
                    </EventStream>
                    """.getBytes(StandardCharsets.UTF_8));
            var manifest = """
                    <?xml version="1.0"?>
                    <MPD xmlns="urn:mpeg:dash:schema:mpd:2011" xmlns:xlink="http://www.w3.org/1999/xlink" \
                    type="static">
                      <Period xlink:href="remote/periods.xml" xlink:actuate="onLoad"/>
                      <Period xlink:href="urn:mpeg:dash:resolve-to-zero:2013"/>
                    </MPD>
                    """;
            var requested = new ArrayList<String>();
            DataReferenceResolver resolver = reference -> {
                requested.add(reference.location());
                return Optional.ofNullable(files.get(reference.location())).map(MediaSource::of);
            };
            try (var demuxer = new DashDemuxer(MediaSource.of(manifest.getBytes(StandardCharsets.UTF_8)),
                    DemuxerOptions.builder().dataReferences(resolver).build())) {
                assertEquals(List.of("v", "w"), demuxer.representations().stream().map(DashRepresentation::id)
                        .toList());
                assertEquals(Optional.of("linked"), demuxer.representations().get(1).adaptationSetId());
                assertEquals(2, demuxer.tracks().size(), "a stream per period");
                var events = demuxer.eventMessages();
                assertEquals(1, events.size(), events.toString());
                assertEquals("urn:example:events", events.getFirst().schemeIdUri());
                assertEquals(500, events.getFirst().presentationTime());
                assertEquals("hello", new String(events.getFirst().messageData(), StandardCharsets.UTF_8).strip());
                var all = packets(demuxer);
                var expected = joined(resolver, DemuxerOptions.defaults(), videoFiles(sample.files()));
                var first = all.stream().filter(packet -> packet.trackId() == 1).toList();
                var second = all.stream().filter(packet -> packet.trackId() == 2).toList();
                assertSame(expected, first, "first period");
                // the second period starts where the first ends, its media at zero
                assertEquals(expected.size(), second.size());
                var length = DashManifest.duration(videoLength(sample.files()));
                assertEquals(expected.getFirst().pts() + length * 15360 / 1_000_000, second.getFirst().pts());
            }
            assertTrue(requested.contains("remote/periods.xml") && requested.contains("remote/set.xml")
                    && requested.contains("events.xml") && requested.contains("unresolvable.xml"),
                    requested.toString());
        }

        @Test
        @DisplayName("removes the remote elements of a chain of links deeper than five")
        void xlinkDepth() throws IOException, InterruptedException {
            var sample = PresentationSamples.of("dash-template", Long.MAX_VALUE);
            var files = new LinkedHashMap<String, byte[]>(sample.files());
            for (var depth = 0; depth < 8; depth++) {
                files.put("p" + depth + ".xml", ("<Period xlink:href=\"p" + (depth + 1) + ".xml\"/>")
                        .getBytes(StandardCharsets.UTF_8));
            }
            var manifest = videoManifest(files, "", "id=\"kept\"", "").replace("</MPD>",
                    "<Period xlink:href=\"p0.xml\"/></MPD>");
            DataReferenceResolver resolver = reference -> Optional.ofNullable(files.get(reference.location()))
                    .map(MediaSource::of);
            try (var demuxer = new DashDemuxer(MediaSource.of(manifest.getBytes(StandardCharsets.UTF_8)),
                    DemuxerOptions.builder().dataReferences(resolver).build())) {
                assertEquals(1, demuxer.representations().size());
                assertEquals(Optional.of("kept"), demuxer.representations().getFirst().periodId());
            }
        }
    }
}
