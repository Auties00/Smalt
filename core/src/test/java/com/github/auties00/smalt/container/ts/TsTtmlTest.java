package com.github.auties00.smalt.container.ts;

import com.github.auties00.smalt.MediaLimits;
import com.github.auties00.smalt.container.ContainerFormat;
import com.github.auties00.smalt.container.ContainerProbe;
import com.github.auties00.smalt.container.Containers;
import com.github.auties00.smalt.container.MuxSupport;
import com.github.auties00.smalt.container.subtitle.TtmlDemuxer;
import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.internal.header.Crc32Mpeg;
import com.github.auties00.smalt.internal.subtitle.StyledText;
import com.github.auties00.smalt.internal.subtitle.TtmlDocument;
import com.github.auties00.smalt.internal.subtitle.TtmlWriter;
import com.github.auties00.smalt.io.MediaSink;
import com.github.auties00.smalt.io.MediaSource;
import com.github.auties00.smalt.metadata.MediaTags;
import com.github.auties00.smalt.metadata.TrackTags;
import com.github.auties00.smalt.subtitle.TtmlProfile;
import com.github.auties00.smalt.testkit.Conformance;
import com.github.auties00.smalt.testkit.Oracle;
import com.github.auties00.smalt.track.Codec;
import com.github.auties00.smalt.track.Packet;
import com.github.auties00.smalt.track.PacketFlag;
import com.github.auties00.smalt.track.PacketSideData;
import com.github.auties00.smalt.track.Track;
import com.github.auties00.smalt.track.TrackDisposition;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.zip.GZIPInputStream;
import java.util.zip.ZipInputStream;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Tests DVB TTML subtitles (ETSI EN 303 560) in transport streams: the TTML subtitling descriptor and the PES data
 * field {@link TsMuxer} writes, as TSDuck and ffprobe read them, the segmentation of long documents under the rules
 * of clause 5.2.3, and the descriptor fields {@link TsDemuxer} reads from IRT's DVB TTML test stream.
 */
@DisplayName("DVB TTML subtitles in transport streams (ETSI EN 303 560)")
class TsTtmlTest {
    /**
     * IRT's DVB TTML test stream as TSDuck keeps it: four TTML PIDs (plain, gzip, auto and mixed segments) with
     * different languages, purposes and profiles.
     */
    private static final String VECTOR = "tsduck-test-211.ts";

    /**
     * The W3C IMSC test suite.
     */
    private static final String IMSC = "imsc-tests-b7f88fe.zip";

    /**
     * The directory of the IMSC test suite inside its archive.
     */
    private static final String IMSC_PREFIX = "imsc-tests-b7f88fee6a181126931a254408440f38d8985224/imsc1/ttml/";

    /**
     * The empty TTML document of ETSI EN 303 560 clause 5.2.3.5.
     */
    private static final String EMPTY = "<tt xml:lang=\"\" xmlns=\"http://www.w3.org/ns/ttml\" />";

    /**
     * The tick rate of the transport stream timestamps.
     */
    private static final long TICKS = 90_000;

    @Test
    @DisplayName("declares TTML as a codec transport streams carry")
    void supported() {
        assertTrue(TsMuxer.supports(Codec.TTML));
        assertTrue(Containers.isMuxable(ContainerFormat.MPEG_TS, Codec.TTML));
    }

    @Test
    @DisplayName("reads the language, purpose and service name of each TTML subtitling descriptor as TSDuck does")
    void demuxedDescriptors() throws IOException, MediaException, InterruptedException {
        var file = Conformance.vector(VECTOR);
        var expected = tsduckDescriptors(file);
        assertEquals(4, expected.size(), "TSDuck lists the four TTML PIDs");
        try (var source = MediaSource.of(file); var demuxer = Containers.openDemuxer(source)) {
            var ttml = demuxer.tracks().stream().filter(track -> track.codec() == Codec.TTML).toList();
            assertEquals(expected.keySet(), ttml.stream().map(Track::id).collect(java.util.stream.Collectors.toSet()));
            for (var track : ttml) {
                var descriptor = expected.get(track.id());
                assertEquals(descriptor.language(), track.language().orElseThrow(), "language of PID " + track.id());
                assertEquals(descriptor.name(), demuxer.trackMetadata(track.id()).get("title"),
                        "service name of PID " + track.id());
                assertEquals(dispositions(descriptor.purpose()), demuxer.trackDisposition(track.id()),
                        "purpose 0x" + Integer.toHexString(descriptor.purpose()) + " of PID " + track.id());
            }
        }
    }

    @Test
    @DisplayName("remuxes the DVB TTML segments of IRT's stream with their descriptors and documents unchanged")
    void remuxesBroadcast() throws Exception {
        var file = Conformance.vector(VECTOR);
        var source = ContainerProbe.demux(file, Containers::openDemuxer);
        var tracks = source.tracks().stream().filter(track -> track.codec() == Codec.TTML).toList();
        var tags = MediaTags.builder();
        var names = new LinkedHashMap<Integer, String>();
        var purposes = new LinkedHashMap<Integer, Set<TrackDisposition>>();
        try (var media = MediaSource.of(file); var demuxer = Containers.openDemuxer(media)) {
            for (var track : tracks) {
                var name = demuxer.trackMetadata(track.id()).get("title");
                var disposition = demuxer.trackDisposition(track.id());
                names.put(track.id(), name);
                purposes.put(track.id(), disposition);
                tags.track(TrackTags.of(track.id(), name, disposition.toArray(TrackDisposition[]::new)));
            }
        }
        var packets = source.order().stream().filter(packet -> tracks.stream()
                .anyMatch(track -> track.id() == packet.trackId())).toList();
        var sink = MediaSink.memory();
        var muxer = new TsMuxer(sink);
        muxer.setTags(tags.build());
        MuxSupport.mux(tracks, packets, muxer);
        var data = sink.toByteArray();
        var output = MuxSupport.save("dvb-ttml-remux.ts", data);

        // TSDuck's analysis finds no error but the PTS leaps of the source: the IRT stream leaves gaps of more than
        // the 3 s TSDuck counts between its segments, which the remux keeps
        var leaps = ptsLeaps(file);
        assertEquals(List.of(13L, 13L, 13L, 13L), new ArrayList<>(leaps.values()), "the source's PTS leaps");
        assertEquals(new ArrayList<>(leaps.values()), new ArrayList<>(ptsLeaps(output).values()));

        // TSDuck reads a TTML subtitling descriptor of the same language, purpose and name on each PID, signalling
        // the IMSC1 text profile for documents of unknown profile
        var described = tsduckDescriptors(output);
        assertEquals(tracks.size(), described.size());
        var order = new ArrayList<>(described.keySet());
        for (var index = 0; index < tracks.size(); index++) {
            var track = tracks.get(index);
            var descriptor = described.get(order.get(index));
            assertEquals(track.language().orElseThrow(), descriptor.language());
            assertEquals(names.get(track.id()), descriptor.name());
            assertEquals(dispositions(descriptor.purpose()), purposes.get(track.id()));
            assertEquals("01", descriptor.profiles());
        }

        // ffprobe reads each PES data field: the segment_mediatime of the packet's time, one uncompressed TTML
        // segment holding the document and a CRC_32 that checks
        var probe = ContainerProbe.probe(output);
        var fields = ContainerProbe.packetData(output);
        for (var index = 0; index < tracks.size(); index++) {
            var written = source.packetsOf(tracks.get(index));
            var stream = index;
            var read = new ArrayList<byte[]>();
            var probed = new ArrayList<ContainerProbe.ProbePacket>();
            for (var packet = 0; packet < probe.packets().size(); packet++) {
                if (probe.packets().get(packet).stream() == stream) {
                    read.add(fields.get(packet));
                    probed.add(probe.packets().get(packet));
                }
            }
            assertEquals(written.size(), read.size(), "segments of stream " + index);
            for (var packet = 0; packet < written.size(); packet++) {
                var field = Field.parse(read.get(packet));
                assertEquals(1, field.type(), "an uncompressed TTML segment");
                assertArrayEquals(written.get(packet).data(), field.document());
                assertEquals(written.get(packet).pts() / 9.0, field.mediaTime(), 1.0,
                        "segment_mediatime is the packet's time, in 100 microseconds");
                assertEquals(written.get(packet).pts() - written.getFirst().pts(),
                        probed.get(packet).pts() - probed.getFirst().pts(), "PTS keep the packet times");
            }
        }

        // Smalt reads the track back with its language, dispositions and name
        try (var media = MediaSource.of(data); var demuxer = Containers.openDemuxer(media)) {
            var read = demuxer.tracks();
            assertEquals(tracks.size(), read.size());
            for (var index = 0; index < tracks.size(); index++) {
                assertEquals(Codec.TTML, read.get(index).codec());
                assertEquals(tracks.get(index).language(), read.get(index).language());
                assertEquals(names.get(tracks.get(index).id()), demuxer.trackMetadata(read.get(index).id()).get("title"));
                assertEquals(purposes.get(tracks.get(index).id()), demuxer.trackDisposition(read.get(index).id()));
            }
        }
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"fillLineGap/FillLineGap003.ttml", "region/mutiple-regions-sequence-001.ttml",
            "timing/timing-on-span-001.ttml"})
    @DisplayName("cuts a TTML file into segments of three seconds that keep the rules of clause 5.2.3.4")
    void segmentsLongDocument(String name) throws Exception {
        var document = imsc(name);
        var source = TtmlDocument.parse(document, MediaLimits.DEFAULT);
        assertTrue(source.endMicros() > 5_000_000, "a document longer than a segment may be active");
        assertTrue(source.images().isEmpty());
        Track track;
        Packet packet;
        try (var demuxer = new TtmlDemuxer(MediaSource.of(document))) {
            track = demuxer.tracks().getFirst();
            packet = demuxer.read();
        }
        var data = MuxSupport.toMemory(List.of(track), List.of(packet), TsMuxer::new);
        var output = MuxSupport.save("dvb-ttml-" + name.replace('/', '-') + ".ts", data);
        assertEquals("01", tsduckDescriptors(output).values().iterator().next().profiles());
        var segments = segments(output);
        var duration = track.timeBase().toMicros(packet.duration());
        assertEquals((duration + 2_999_999) / 3_000_000, segments.size(), "one segment per started three seconds");
        var seen = new HashSet<String>();
        for (var index = 0; index < segments.size(); index++) {
            var segment = segments.get(index);
            var activation = index * 3_000_000L;
            assertEquals(activation / 100, segment.field().mediaTime(), "segment_mediatime of segment " + index);
            assertEquals(index * 3 * TICKS, segment.pts() - segments.getFirst().pts(), "PTS of segment " + index);
            var text = new String(segment.field().document(), StandardCharsets.UTF_8);
            var cues = TtmlDocument.parse(segment.field().document(), MediaLimits.DEFAULT).cues();
            if (cues.isEmpty()) {
                assertEquals(EMPTY, text, "a segment without subtitles is the empty document");
            }
            for (var cue : cues) {
                assertTrue(cue.endMicros() > activation, "no element ends before the segment mediatime");
                assertTrue(cue.startMicros() <= activation + 5_000_000,
                        "no element begins later than the maximum period of activation");
                seen.add(key(cue));
            }
        }
        var expected = new HashSet<String>();
        for (var cue : source.cues()) {
            expected.add(key(cue));
        }
        assertEquals(expected, seen, "the segments carry every cue of the document, with its times");

        // Smalt reads one TTML document per segment back
        var read = MuxSupport.demux(data);
        assertEquals(segments.size(), read.packetsOf(read.tracks().getFirst()).size());
    }

    @Test
    @DisplayName("writes the cut segments as EBU-TT-D documents and signals that profile when the options ask for it")
    void segmentsEbuTtD() throws Exception {
        var cues = new ArrayList<TtmlDocument.Cue>();
        for (var index = 0; index < 6; index++) {
            cues.add(new TtmlDocument.Cue(index * 2_000_000L + 500_000, index * 2_000_000L + 1_800_000,
                    new StyledText(List.of(StyledText.Run.of("line " + index, 0)), 2, Double.NaN, Double.NaN, "")));
        }
        var document = TtmlWriter.writeStyled(cues, TtmlProfile.EBU_TT_D);
        var track = TtmlWriter.track(1, TtmlProfile.EBU_TT_D);
        var packet = new Packet(1, document, 0, 0, 12_000, Set.of(PacketFlag.KEY), PacketSideData.NONE);
        var options = TsMuxerOptions.builder().ttmlProfile(TtmlProfile.EBU_TT_D).build();
        var data = MuxSupport.toMemory(List.of(track), List.of(packet), sink -> new TsMuxer(sink, options));
        var output = MuxSupport.save("dvb-ttml-ebu.ts", data);
        assertEquals("02", tsduckDescriptors(output).values().iterator().next().profiles());
        var segments = segments(output);
        assertEquals(4, segments.size());
        for (var segment : segments) {
            var text = new String(segment.field().document(), StandardCharsets.UTF_8);
            assertTrue(text.contains("urn:ebu:tt:metadata") && text.contains("conformsToStandard"),
                    "an EBU-TT-D document: " + text);
        }
    }

    @Test
    @DisplayName("accepts the IMSC1 text and EBU-TT-D profiles only")
    void dvbProfiles() {
        assertEquals(TtmlProfile.IMSC1_TEXT, TsMuxerOptions.defaults().ttmlProfile());
        assertEquals(TtmlProfile.EBU_TT_D, TsMuxerOptions.builder().ttmlProfile(TtmlProfile.EBU_TT_D).build()
                .ttmlProfile());
        for (var profile : List.of(TtmlProfile.IMSC1_1_TEXT, TtmlProfile.SMPTE_TT)) {
            assertThrows(IllegalArgumentException.class, () -> TsMuxerOptions.builder().ttmlProfile(profile));
        }
    }

    @Test
    @DisplayName("compresses a document that does not fit a PES packet with gzip, as a type 2 segment")
    void compressesLargeDocument() throws Exception {
        var text = new StringBuilder("<tt xmlns=\"http://www.w3.org/ns/ttml\" xml:lang=\"en\"><body><div>");
        for (var index = 0; index < 3000; index++) {
            text.append("<p begin=\"1s\" end=\"2s\">subtitle line number ").append(index).append("</p>");
        }
        text.append("</div></body></tt>");
        var document = text.toString().getBytes(StandardCharsets.UTF_8);
        assertTrue(document.length > 0xFFFF);
        var packet = new Packet(1, document, 0, 0, 4_000, Set.of(PacketFlag.KEY), PacketSideData.NONE);
        var data = MuxSupport.toMemory(List.of(TtmlWriter.track(1)), List.of(packet), TsMuxer::new);
        var segments = segments(MuxSupport.save("dvb-ttml-gzip.ts", data));
        assertEquals(1, segments.size());
        assertEquals(2, segments.getFirst().field().type(), "a gzip compressed TTML segment");
        try (var gzip = new GZIPInputStream(new ByteArrayInputStream(segments.getFirst().field().document()))) {
            assertArrayEquals(document, gzip.readAllBytes());
        }
        var read = MuxSupport.demux(data);
        var documents = read.packetsOf(read.tracks().getFirst());
        assertEquals(1, documents.size());
        assertEquals(3000, TtmlDocument.parse(documents.getFirst().data(), MediaLimits.DEFAULT).cues().size());
    }

    @Test
    @DisplayName("refuses a document that does not fit a PES packet even compressed, an image document and a"
            + " packet that is not TTML")
    void refusesUncarriable() throws MediaException.Malformed, MediaException.Unsupported,
            MediaException.LimitExceeded {
        var random = new Random(303_560);
        var text = new StringBuilder("<tt xmlns=\"http://www.w3.org/ns/ttml\"><body><div><p begin=\"0s\" end=\"1s\">");
        for (var index = 0; index < 200_000; index++) {
            var letter = random.nextInt(52);
            text.append((char) (letter < 26 ? 'a' + letter : 'A' + letter - 26));
        }
        text.append("</p></div></body></tt>");
        var image = "<tt xmlns=\"http://www.w3.org/ns/ttml\" xmlns:tts=\"http://www.w3.org/ns/ttml#styling\""
                + " xmlns:smpte=\"" + TtmlDocument.SMPTE + "\" tts:extent=\"64px 32px\"><head><metadata>"
                + "<smpte:image xml:id=\"s\" imagetype=\"PNG\" encoding=\"Base64\">iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAA"
                + "AfFcSJAAAAEElEQVR4AQEFAPr/ACBAYP8DBAHA/ZpMfwAAAABJRU5ErkJggg==</smpte:image></metadata><layout>"
                + "<region xml:id=\"a\" tts:origin=\"0px 0px\" tts:extent=\"16px 16px\"/></layout></head><body>"
                + "<div region=\"a\" begin=\"0s\" end=\"2s\" smpte:backgroundImage=\"#s\"/></body></tt>";
        var expected = List.<Class<? extends MediaException>>of(MediaException.CapacityExceeded.class,
                MediaException.Unsupported.class, MediaException.Malformed.class);
        var documents = List.of(text.toString(), image, "not a document");
        for (var index = 0; index < documents.size(); index++) {
            var muxer = new TsMuxer(MediaSink.memory());
            muxer.addTrack(TtmlWriter.track(1));
            var packet = new Packet(1, documents.get(index).getBytes(StandardCharsets.UTF_8), 0, 0, 2_000,
                    Set.of(PacketFlag.KEY), PacketSideData.NONE);
            assertThrows(expected.get(index), () -> muxer.writePacket(packet));
        }
    }

    /**
     * The fields of a TTML subtitling descriptor as TSDuck prints them.
     *
     * @param language the ISO 639 language code
     * @param purpose the subtitle purpose
     * @param profiles the DVB TTML profiles, as hexadecimal bytes separated by spaces
     * @param name the service name, or {@code null}
     */
    private record Descriptor(String language, int purpose, String profiles, String name) {
    }

    /**
     * Runs TSDuck's tables plugin on the program map of a stream and returns the TTML subtitling descriptors.
     *
     * @param file the transport stream
     * @return the descriptors by PID, in program map order
     */
    private static Map<Integer, Descriptor> tsduckDescriptors(Path file) throws IOException {
        Oracle.assume(Oracle.Tool.TSP);
        var log = Oracle.runMerged(Oracle.Tool.TSP, Duration.ofMinutes(2), List.of("-I", "file", file.toString(), "-P",
                "tables", "--tid", "2", "--max-tables", "1", "-O", "drop"));
        var result = new LinkedHashMap<Integer, Descriptor>();
        var streams = log.split("Elementary stream: ");
        var pid = Pattern.compile("PID: 0x[0-9A-Fa-f]+ \\(([0-9]+)\\)");
        for (var index = 1; index < streams.length; index++) {
            var block = streams[index];
            if (!block.contains("TTML Subtitling")) {
                continue;
            }
            var number = pid.matcher(block);
            assertTrue(number.find(), block);
            var language = field(block, "ISO 639 language code: ([a-z]{3})");
            var purpose = Integer.decode(field(block, "Subtitle purpose: (0x[0-9A-Fa-f]+)"));
            var profiles = field(block, "DVB TTML profile: ([0-9A-Fa-f ]+)").strip();
            var name = block.contains("Service Name: ") ? field(block, "Service Name: ([^\\r\\n]*)").strip() : null;
            result.put(Integer.parseInt(number.group(1)), new Descriptor(language, purpose, profiles, name));
        }
        return result;
    }

    /**
     * Runs TSDuck's analyze plugin on a stream, fails on any error it counts other than a PTS leap, and returns the
     * PTS leaps of the PES private data PIDs.
     *
     * @param file the transport stream
     * @return the number of PTS leaps by PID, in PID order
     */
    private static Map<Integer, Long> ptsLeaps(Path file) throws IOException {
        Oracle.assume(Oracle.Tool.TSP);
        var log = Oracle.runMerged(Oracle.Tool.TSP, Duration.ofMinutes(2), List.of("-I", "file", file.toString(), "-P",
                "analyze", "--normalized", "-O", "drop"));
        var result = new java.util.TreeMap<Integer, Long>();
        for (var line : log.split("\\r?\\n")) {
            if (line.startsWith("ts:")) {
                for (var key : List.of("invalidsyncs", "transporterrors", "suspectignored", "unreferencedpids")) {
                    assertEquals("0", value(line, key), key + " in " + line);
                }
            } else if (line.startsWith("pid:")) {
                for (var key : List.of("discontinuities", "duplicated", "invalidscrambling", "invalidpesprefix",
                        "pcrleap", "dtsleap")) {
                    var count = value(line, key);
                    assertTrue(count == null || count.equals("0"), key + " in " + line);
                }
                if (line.contains("description=MPEG-2 PES private data")) {
                    result.put(Integer.parseInt(value(line, "pid")), Long.parseLong(value(line, "ptsleap")));
                }
            }
        }
        return result;
    }

    /**
     * Returns the value of a {@code key=value} field of a normalized TSDuck report line.
     *
     * @param line the line
     * @param key the key
     * @return the value, or {@code null} when the line has none
     */
    private static String value(String line, String key) {
        var matcher = Pattern.compile("(?:^|:)" + key + "=([^:]*)").matcher(line);
        return matcher.find() ? matcher.group(1) : null;
    }

    /**
     * Returns the first group of a pattern in a text.
     *
     * @param text the text
     * @param regex the pattern, with one group
     * @return the group
     */
    private static String field(String text, String regex) {
        var matcher = Pattern.compile(regex).matcher(text);
        assertTrue(matcher.find(), regex + " in " + text);
        return matcher.group(1);
    }

    /**
     * Returns the dispositions a {@code subtitle_purpose} names, as ETSI EN 303 560 Table 2 describes it.
     *
     * @param purpose the purpose
     * @return the dispositions
     */
    private static Set<TrackDisposition> dispositions(int purpose) {
        return switch (purpose) {
            case 0x10, 0x11, 0x12 -> Set.of(TrackDisposition.HEARING_IMPAIRED);
            case 0x30 -> Set.of(TrackDisposition.DESCRIPTIONS);
            case 0x31 -> Set.of(TrackDisposition.COMMENTARY);
            default -> Set.of();
        };
    }

    /**
     * A PES data field of a DVB TTML stream (ETSI EN 303 560 Table 16).
     *
     * @param mediaTime the {@code segment_mediatime}, in 100 microseconds
     * @param type the type of the TTML segment
     * @param document the segment data
     */
    private record Field(long mediaTime, int type, byte[] document) {
        /**
         * Parses a PES data field holding one segment, checking its length and {@code CRC_32}.
         *
         * @param data the field
         * @return the field
         */
        static Field parse(byte[] data) {
            assertEquals(0, Crc32Mpeg.update(Crc32Mpeg.MPEG_INIT, data, 0, data.length),
                    "the CRC_32 of the PES data field checks");
            var mediaTime = 0L;
            for (var index = 0; index < 6; index++) {
                mediaTime = mediaTime << 8 | (data[index] & 0xFF);
            }
            assertEquals(1, data[6] & 0xFF, "num_of_segments");
            var length = (data[8] & 0xFF) << 8 | (data[9] & 0xFF);
            assertEquals(data.length, 10 + length + 4, "segment_length");
            return new Field(mediaTime, data[7] & 0xFF, java.util.Arrays.copyOfRange(data, 10, 10 + length));
        }
    }

    /**
     * A segment as ffprobe reads it.
     *
     * @param pts the PTS
     * @param field the PES data field
     */
    private record Segment(long pts, Field field) {
    }

    /**
     * Reads the PES packets of the first stream of a transport stream with ffprobe.
     *
     * @param file the stream
     * @return the segments, in order
     */
    private static List<Segment> segments(Path file) throws IOException {
        var probe = ContainerProbe.probe(file);
        var data = ContainerProbe.packetData(file);
        var result = new ArrayList<Segment>();
        for (var index = 0; index < probe.packets().size(); index++) {
            var packet = probe.packets().get(index);
            if (packet.stream() == 0) {
                result.add(new Segment(packet.pts(), Field.parse(data.get(index))));
            }
        }
        assertFalse(result.isEmpty(), "ffprobe reads the TTML PES packets");
        return result;
    }

    /**
     * Reads a document of the IMSC test suite.
     *
     * @param name the path of the document under the suite's {@code imsc1/ttml} directory
     * @return the document
     */
    private static byte[] imsc(String name) throws IOException {
        try (var zip = new ZipInputStream(Conformance.open(Conformance.vector(IMSC)))) {
            for (var entry = zip.getNextEntry(); entry != null; entry = zip.getNextEntry()) {
                if (entry.getName().equals(IMSC_PREFIX + name)) {
                    return zip.readAllBytes();
                }
            }
        }
        throw new AssertionError(name + " is not in the IMSC test suite");
    }

    /**
     * Returns the times and text of a cue, to compare the cues of documents.
     *
     * @param cue the cue
     * @return the key
     */
    private static String key(TtmlDocument.Cue cue) {
        return cue.startMicros() + "-" + cue.endMicros() + ":" + cue.text().plain();
    }
}
