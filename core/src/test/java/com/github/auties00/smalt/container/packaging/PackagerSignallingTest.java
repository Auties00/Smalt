package com.github.auties00.smalt.container.packaging;

import com.github.auties00.smalt.container.DemuxerOptions;
import com.github.auties00.smalt.container.EventMessage;
import com.github.auties00.smalt.container.dash.DashDemuxer;
import com.github.auties00.smalt.container.hls.HlsDemuxer;
import com.github.auties00.smalt.container.hls.HlsDemuxerOptions;
import com.github.auties00.smalt.container.hls.HlsVariant;
import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.io.MediaSource;
import com.github.auties00.smalt.subtitle.ClosedCaptions;
import com.github.auties00.smalt.testkit.Conformance;
import com.github.auties00.smalt.testkit.Oracle;
import com.github.auties00.smalt.testkit.Scratch;
import com.github.auties00.smalt.testkit.validate.Validators;
import com.github.auties00.smalt.track.TrackKind;
import java.io.IOException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Packages presentations with the signalling of rfc8216bis and ISO/IEC 23009-1 beyond the media: HLS date ranges of
 * timed events (SCTE-35 breaks mapped as rfc8216bis clause 4.4.5.1.1 asks, read back by Smalt's HLS demuxer), the
 * session keys and session data of the master playlist, content steering over two pathways (the DASH demuxer failing
 * over to the second when the first is gone, ffmpeg playing the master playlist), and the closed captions a variant's
 * video carries, on the Comcast caption-inspector vector whose CEA-608 channels 1 and 3 and CEA-708 services 1 to 6
 * its reference files list, ffmpeg finding the caption data in every frame of the packaged video that held it.
 */
@DisplayName("Packager signalling")
class PackagerSignallingTest {
    private static final Instant START = Instant.parse("2026-01-01T00:00:00Z");

    private static final byte[] KEY = HexFormat.of().parseHex("00112233445566778899aabbccddeeff");

    /**
     * Returns an SCTE-35 {@code splice_info_section} of a {@code splice_insert} (ANSI/SCTE 35 clause 9.7.3), with its
     * CRC.
     */
    private static byte[] spliceInsert(long eventId, boolean out, long pts, long duration) {
        var command = new ByteArrayOutputStream();
        writeInt(command, eventId);
        command.write(0x7F);
        command.write((out ? 0x80 : 0) | 0x40 | (duration >= 0 ? 0x20 : 0) | 0x0F);
        command.write(0xFE | (int) (pts >>> 32 & 1));
        writeInt(command, pts & 0xFFFFFFFFL);
        if (duration >= 0) {
            command.write(0xFE | (int) (duration >>> 32 & 1));
            writeInt(command, duration & 0xFFFFFFFFL);
        }
        command.writeBytes(new byte[4]);
        return section(5, command.toByteArray());
    }

    /** Returns an SCTE-35 {@code splice_info_section} of a {@code time_signal} (clause 9.7.4), with its CRC. */
    private static byte[] timeSignal(long pts) {
        var command = new ByteArrayOutputStream();
        command.write(0xFE | (int) (pts >>> 32 & 1));
        writeInt(command, pts & 0xFFFFFFFFL);
        return section(6, command.toByteArray());
    }

    private static byte[] section(int type, byte[] command) {
        var length = 11 + command.length + 2 + 4;
        var section = new ByteArrayOutputStream();
        section.write(0xFC);
        section.write(0x30 | length >>> 8);
        section.write(length & 0xFF);
        section.writeBytes(new byte[7]);
        section.write(0xFF);
        section.write(0xF0 | command.length >>> 8);
        section.write(command.length & 0xFF);
        section.write(type);
        section.writeBytes(command);
        section.writeBytes(new byte[2]);
        var bytes = section.toByteArray();
        var crc = 0xFFFFFFFF;
        for (var value : bytes) {
            crc ^= (value & 0xFF) << 24;
            for (var bit = 0; bit < 8; bit++) {
                crc = (crc & 0x80000000) != 0 ? crc << 1 ^ 0x04C11DB7 : crc << 1;
            }
        }
        section.write(crc >>> 24);
        section.write(crc >>> 16 & 0xFF);
        section.write(crc >>> 8 & 0xFF);
        section.write(crc & 0xFF);
        return section.toByteArray();
    }

    private static void writeInt(ByteArrayOutputStream stream, long value) {
        stream.write((int) (value >>> 24 & 0xFF));
        stream.write((int) (value >>> 16 & 0xFF));
        stream.write((int) (value >>> 8 & 0xFF));
        stream.write((int) (value & 0xFF));
    }

    private static List<String> lines(String text, String prefix) {
        return text.lines().filter(line -> line.startsWith(prefix)).toList();
    }

    @Test
    @DisplayName("list the events as HLS date ranges, a splice_insert break as SCTE35-OUT and SCTE35-IN of one ID")
    void dateRanges() throws Exception {
        var input = Presentations.video("320x240", "400k", 30, 6);
        var directory = Presentations.directory("signalling-dateranges");
        var out = spliceInsert(42, true, 180_000, 270_000);
        var in = spliceInsert(42, false, 405_000, -1);
        var signal = timeSignal(90_000);
        var beacon = "https://example.com/beacon".getBytes(StandardCharsets.UTF_8);
        var events = List.of(
                EventMessage.of("urn:scte:scte35:2013:bin", "", 90_000, 180_000, 270_000, 1, out),
                EventMessage.of("urn:scte:scte35:2013:bin", "", 90_000, 405_000, EventMessage.UNKNOWN_DURATION, 2, in),
                EventMessage.of("urn:scte:scte35:2013:bin", "", 90_000, 90_000, EventMessage.UNKNOWN_DURATION, 3, signal),
                EventMessage.of("urn:mpeg:dash:event:callback:2015", "1", 1000, 1000, 1000, 0, beacon));
        var options = PackagingOptions.cmaf().toBuilder().segmentMicros(2_000_000).programDateTime(START)
                .events(events).build();
        Presentations.pack(directory, options, List.of(new Presentations.Input(input, builder -> builder.name("v"))));
        var master = directory.resolve("master.m3u8");
        Validators.assertValidHls(master);
        Validators.assertValidDash(directory.resolve("manifest.mpd"));
        var hex = HexFormat.of();
        var expected = List.of(
                "#EXT-X-DATERANGE:ID=\"scte35-3\",START-DATE=\"2026-01-01T00:00:01.000Z\",SCTE35-CMD=0x"
                        + hex.formatHex(signal),
                "#EXT-X-DATERANGE:ID=\"urn:mpeg:dash:event:callback:2015/1/0\",CLASS=\"urn:mpeg:dash:event:callback:"
                        + "2015\",START-DATE=\"2026-01-01T00:00:01.000Z\",DURATION=1.000000,X-EVENT-VALUE=\"1\","
                        + "X-EVENT-DATA=0x" + hex.formatHex(beacon),
                "#EXT-X-DATERANGE:ID=\"splice-42-1\",START-DATE=\"2026-01-01T00:00:02.000Z\",PLANNED-DURATION="
                        + "3.000000,SCTE35-OUT=0x" + hex.formatHex(out),
                "#EXT-X-DATERANGE:ID=\"splice-42-1\",START-DATE=\"2026-01-01T00:00:02.000Z\",DURATION=2.500000,"
                        + "SCTE35-IN=0x" + hex.formatHex(in));
        for (var playlist : List.of("v_video.m3u8", "v_audio.m3u8")) {
            assertEquals(expected, lines(Files.readString(directory.resolve(playlist)), "#EXT-X-DATERANGE:"), playlist);
        }
        // Smalt's HLS demuxer reads the date ranges back, the break's two tags as one range
        try (var demuxer = Presentations.hls(master)) {
            var ranges = demuxer.dateRanges();
            assertEquals(3, ranges.size(), ranges.toString());
            var splice = ranges.stream().filter(range -> range.id().equals("splice-42-1")).findFirst().orElseThrow();
            assertEquals(START.plusSeconds(2), splice.startDate());
            assertArrayEquals(out, splice.scte35Out().orElseThrow());
            assertArrayEquals(in, splice.scte35In().orElseThrow());
            assertEquals(Optional.of(Duration.ofMillis(2500)), splice.duration());
            assertEquals(Optional.of(Duration.ofSeconds(3)), splice.plannedDuration());
            var callback = ranges.stream().filter(range -> range.rangeClass().isPresent()).findFirst().orElseThrow();
            assertEquals("urn:mpeg:dash:event:callback:2015", callback.rangeClass().orElseThrow());
            assertEquals("1", callback.clientAttributes().get("X-EVENT-VALUE"));
            var command = ranges.stream().filter(range -> range.id().equals("scte35-3")).findFirst().orElseThrow();
            assertArrayEquals(signal, command.scte35Command().orElseThrow());
        }
        // the DASH manifest keeps its event streams
        try (var demuxer = Presentations.dash(directory.resolve("manifest.mpd"))) {
            assertEquals(events.size(), demuxer.eventMessages().size());
        }
        // ffmpeg plays the playlists with their date ranges
        assertEquals(Presentations.packets(input), Presentations.packets(master));
    }

    @Test
    @DisplayName("carry SCTE-35 and ID3 events in band in SCTE 35 and ID3 streams of transport stream segments")
    void transportStreamEvents() throws IOException, MediaException, InterruptedException {
        var input = Presentations.video("320x240", "400k", 30, 6);
        var directory = Presentations.directory("signalling-ts-events");
        var splice = HexFormat.of().parseHex("fc302500000000000000fff014056b0737427fefff18d29320fe000dbba0000000000000"
                + "630264f0");
        var id3 = new byte[]{'I', 'D', '3', 4, 0, 0, 0, 0, 0, 0};
        var boundary = new byte[]{'I', 'D', '3', 4, 0, 0, 0, 0, 0, 0, 2};
        // the second tag falls on the key frame that opens the second segment, and goes into that segment
        var events = List.of(EventMessage.of("urn:scte:scte35:2013:bin", "", 90_000, 90_000 * 3, 90_000 * 30, 7,
                        splice),
                EventMessage.of("https://aomedia.org/emsg/ID3", "", 1000, 1500, EventMessage.UNKNOWN_DURATION, 8, id3),
                EventMessage.of("https://developer.apple.com/streaming/emsg-id3", "", 1000, 2000,
                        EventMessage.UNKNOWN_DURATION, 9, boundary));
        var options = PackagingOptions.hls().toBuilder().segmentMicros(2_000_000)
                .eventDelivery(PackagingOptions.EventDelivery.IN_BAND).events(events).build();
        try (var source = MediaSource.of(input)) {
            Packager.pack(List.of(Rendition.of("v", source)), PackageOutput.directory(directory), options);
        }
        Validators.assertValidHls(directory.resolve("master.m3u8"));
        var joined = new ByteArrayOutputStream();
        try (var files = Files.list(directory)) {
            for (var file : files.map(Path::getFileName).map(Path::toString).filter(name -> name.endsWith(".ts"))
                    .sorted().toList()) {
                joined.writeBytes(Files.readAllBytes(directory.resolve(file)));
            }
        }
        try (var demuxer = new com.github.auties00.smalt.container.ts.TsDemuxer(MediaSource.of(
                joined.toByteArray()))) {
            var video = demuxer.tracks().stream().filter(track -> track.kind() == TrackKind.VIDEO).findFirst()
                    .orElseThrow();
            var data = demuxer.tracks().stream().filter(track -> track.kind() == TrackKind.DATA)
                    .map(track -> (com.github.auties00.smalt.track.DataTrack) track).toList();
            assertEquals(List.of("scte35", "id3"), data.stream().map(track -> track.handler().orElseThrow()).toList());
            var packets = new java.util.HashMap<Integer, List<com.github.auties00.smalt.track.Packet>>();
            for (var packet = demuxer.read(); packet != null; packet = demuxer.read()) {
                packets.computeIfAbsent(packet.trackId(), _ -> new ArrayList<>()).add(packet);
            }
            var first = packets.get(video.id()).stream().mapToLong(com.github.auties00.smalt.track.Packet::pts).min()
                    .orElseThrow();
            var cues = packets.get(data.get(0).id());
            assertEquals(1, cues.size(), "the splice information");
            assertEquals(0xFC, cues.getFirst().data()[0] & 0xFF, "a splice_info_section");
            var tags = packets.get(data.get(1).id());
            assertEquals(2, tags.size(), "the ID3 tags");
            assertArrayEquals(id3, tags.getFirst().data());
            assertArrayEquals(boundary, tags.get(1).data());
            // the tag is presented at 1.5 seconds of the media timeline, which starts with the first video frame
            assertEquals(135_000, data.get(1).timeBase().rescale(tags.getFirst().pts(), video.timeBase()) - first);
        }
        try (var demuxer = new com.github.auties00.smalt.container.ts.TsDemuxer(MediaSource.of(
                Files.readAllBytes(directory.resolve("v_00002.ts"))))) {
            var found = false;
            for (var packet = demuxer.read(); packet != null; packet = demuxer.read()) {
                found |= java.util.Arrays.equals(boundary, packet.data());
            }
            assertTrue(found, "the tag at the boundary is in the segment that starts there");
        }
        // the other schemes have no transport stream carriage
        assertThrows(IllegalArgumentException.class, () -> PackagingOptions.hls().toBuilder()
                .eventDelivery(PackagingOptions.EventDelivery.IN_BAND)
                .events(List.of(EventMessage.of("urn:example", "", 1000, 0, 0, 0, new byte[]{1}))).build());
    }

    @Test
    @DisplayName("drop the date ranges a live window no longer reaches, and reject what date ranges cannot carry")
    void liveDateRanges() throws IOException, MediaException, InterruptedException {
        var input = Presentations.video("320x240", "400k", 30, 8);
        var directory = Presentations.directory("signalling-dateranges-live");
        var output = new Presentations.Recording(directory, (name, bytes) -> {
            if (name.endsWith(".m3u8")) {
                Validators.assertValidHls(directory.resolve(name));
            }
        });
        var events = List.of(EventMessage.of("urn:example:ad", "", 1000, 500, 500, 7, new byte[0]));
        try (var source = MediaSource.of(input)) {
            Packager.pack(List.of(Rendition.of("v", source)), output, PackagingOptions.hlsCmaf().toBuilder()
                    .segmentMicros(1_000_000).presentation(PackagingOptions.Presentation.LIVE).windowSegments(3)
                    .targetDuration(1).programDateTime(START).events(events).build());
        }
        var versions = output.texts("v_video.m3u8");
        var tag = "#EXT-X-DATERANGE:ID=\"urn:example:ad//7\",CLASS=\"urn:example:ad\",START-DATE="
                + "\"2026-01-01T00:00:00.500Z\",DURATION=0.500000\n";
        assertTrue(versions.getFirst().contains(tag), versions.getFirst());
        assertFalse(versions.getLast().contains("#EXT-X-DATERANGE"), "the window left the range: "
                + versions.getLast());
        // a date range needs a program date and time, and quoted attributes without quotes
        assertThrows(IllegalArgumentException.class, () -> PackagingOptions.hlsCmaf().toBuilder().events(events)
                .build());
        assertThrows(IllegalArgumentException.class, () -> PackagingOptions.hlsCmaf().toBuilder().programDateTime(START)
                .events(List.of(EventMessage.of("urn:x", "a\"b", 1, 0, 0, 0, new byte[0]))).build());
    }

    @Test
    @DisplayName("preload the segment key with EXT-X-SESSION-KEY and list the session data")
    void sessionKeyAndData() throws IOException, MediaException, InterruptedException {
        var input = Presentations.video("320x240", "400k", 30, 4);
        var directory = Presentations.directory("signalling-session");
        var encryption = PackagingEncryption.forAes128(KEY, "key.bin").toBuilder().keyFileName("key.bin").build();
        var data = List.of(SessionData.ofValue("com.example.title", "Test pattern").withLanguage("en"),
                SessionData.ofValue("com.example.title", "Mire").withLanguage("fr"),
                SessionData.ofUri("com.example.info", "info.json", SessionData.Format.JSON),
                SessionData.ofUri("com.example.blob", "blob.bin", SessionData.Format.RAW));
        Presentations.pack(directory, PackagingOptions.hls().toBuilder().segmentMicros(2_000_000).encryption(encryption)
                .sessionData(data).build(), List.of(new Presentations.Input(input, builder -> builder.name("v"))));
        var master = directory.resolve("master.m3u8");
        Validators.assertValidHls(master);
        var text = Presentations.text(master);
        var media = Presentations.text(directory.resolve("v.m3u8"));
        var key = lines(media, "#EXT-X-KEY:").getFirst().substring("#EXT-X-KEY:".length());
        assertEquals(List.of("#EXT-X-SESSION-KEY:" + key), lines(text, "#EXT-X-SESSION-KEY:"));
        assertEquals(List.of(
                "#EXT-X-SESSION-DATA:DATA-ID=\"com.example.title\",VALUE=\"Test pattern\",LANGUAGE=\"en\"",
                "#EXT-X-SESSION-DATA:DATA-ID=\"com.example.title\",VALUE=\"Mire\",LANGUAGE=\"fr\"",
                "#EXT-X-SESSION-DATA:DATA-ID=\"com.example.info\",URI=\"info.json\"",
                "#EXT-X-SESSION-DATA:DATA-ID=\"com.example.blob\",URI=\"blob.bin\",FORMAT=RAW"),
                lines(text, "#EXT-X-SESSION-DATA:"));
        // the demuxer opens the master playlist, its session key first, and decrypts the segments
        var original = Presentations.source(input, TrackKind.VIDEO);
        try (var demuxer = Presentations.hls(master)) {
            var read = Presentations.streams(demuxer).stream().filter(stream -> stream.track().kind()
                    == TrackKind.VIDEO).findFirst().orElseThrow();
            // transport stream segments carry the H.264 frames in Annex B form: their timing is compared
            Presentations.assertSamePackets("video", original, read, read.startMicros() - original.startMicros(),
                    false);
        }
        assertEquals(Presentations.packets(input), Presentations.packets(master));
        assertThrows(IllegalArgumentException.class, () -> PackagingOptions.dash().toBuilder().sessionData(data)
                .build(), "session data without HLS");
        assertThrows(IllegalArgumentException.class, () -> PackagingOptions.hls().toBuilder().sessionData(List.of(
                SessionData.ofValue("a", "1"), SessionData.ofValue("a", "2"))).build(), "one identifier twice");
        assertThrows(IllegalArgumentException.class, () -> new SessionData("a", Optional.of("1"),
                Optional.of("u"), SessionData.Format.JSON, Optional.empty()));
        assertThrows(IllegalArgumentException.class, () -> SessionData.ofValue("a", "\"quoted\""));
        assertThrows(IllegalArgumentException.class, () -> SessionData.ofValue("a", "1").withLanguage("not a tag"));
    }

    @Test
    @DisplayName("repeat the streams for each content steering pathway, and fail over between DASH pathways")
    void contentSteering() throws Exception {
        var input = Presentations.video("320x240", "400k", 30, 4);
        var audio = Presentations.audio(440, "eng");
        // the pathway copies of an earlier run first, which the scratch directory's cleaning leaves
        for (var pathway : List.of("cdn-a", "cdn-b")) {
            Presentations.deleteAll(Scratch.directory("packaging-output").resolve("signalling-steering")
                    .resolve(pathway));
            Files.deleteIfExists(Scratch.directory("packaging-output").resolve("signalling-steering").resolve(pathway));
        }
        var directory = Presentations.directory("signalling-steering");
        var steering = new ContentSteering("https://steering.example.com/manifest.json", List.of(
                new ContentSteering.Pathway("cdn-a", "cdn-a/"), new ContentSteering.Pathway("cdn-b", "cdn-b/")),
                true);
        Presentations.pack(directory, PackagingOptions.cmaf().toBuilder().segmentMicros(2_000_000).trickPlay(true)
                .contentSteering(steering).build(), List.of(
                new Presentations.Input(input, builder -> builder.name("v")),
                new Presentations.Input(audio, builder -> builder.name("en").kind(Rendition.Kind.AUDIO))));
        // the application serves the files on each pathway
        for (var pathway : List.of("cdn-a", "cdn-b")) {
            Files.createDirectories(directory.resolve(pathway));
            try (var files = Files.list(directory)) {
                for (var file : files.filter(Files::isRegularFile).toList()) {
                    var name = file.getFileName().toString();
                    if (!name.equals("master.m3u8") && !name.equals("manifest.mpd")) {
                        Files.copy(file, directory.resolve(pathway).resolve(name), StandardCopyOption.REPLACE_EXISTING);
                    }
                }
            }
        }
        var master = directory.resolve("master.m3u8");
        Validators.assertValidHls(master);
        Validators.assertValidDash(directory.resolve("manifest.mpd"));
        var text = Presentations.text(master);
        assertEquals(List.of("#EXT-X-CONTENT-STEERING:SERVER-URI=\"https://steering.example.com/manifest.json\","
                + "PATHWAY-ID=\"cdn-a\""), lines(text, "#EXT-X-CONTENT-STEERING:"));
        var variants = lines(text, "#EXT-X-STREAM-INF:");
        assertEquals(2, variants.size(), text);
        assertTrue(variants.get(0).contains(",AUDIO=\"audio-cdn-a\"") && variants.get(0).endsWith(
                ",PATHWAY-ID=\"cdn-a\""), variants.get(0));
        assertTrue(variants.get(1).contains(",AUDIO=\"audio-cdn-b\"") && variants.get(1).endsWith(
                ",PATHWAY-ID=\"cdn-b\""), variants.get(1));
        assertTrue(text.contains("\ncdn-a/v_video.m3u8\n") && text.contains("\ncdn-b/v_video.m3u8\n"), text);
        assertTrue(text.contains("GROUP-ID=\"audio-cdn-b\",NAME=\"en\"") && text.contains(",URI=\"cdn-b/en_audio.m3u8\""),
                text);
        assertEquals(2, lines(text, "#EXT-X-I-FRAME-STREAM-INF:").size(), text);
        // the HLS demuxer plays the variant of one pathway
        try (var demuxer = HlsDemuxer.open(master, DemuxerOptions.defaults(), HlsDemuxerOptions.defaults()
                .toBuilder().variantSelector(list -> list.stream().filter(variant -> "cdn-b".equals(variant
                        .attributes().get("PATHWAY-ID"))).findFirst().orElseThrow()).build())) {
            assertTrue(demuxer.variants().stream().map(HlsVariant::uri).anyMatch(uri -> uri.contains("cdn-b")));
            var read = Presentations.streams(demuxer).stream().filter(stream -> stream.track().kind()
                    == TrackKind.VIDEO).findFirst().orElseThrow();
            var original = Presentations.source(input, TrackKind.VIDEO);
            Presentations.assertSamePackets("video", original, read, read.startMicros() - original.startMicros(),
                    true);
        }
        var manifest = Presentations.text(directory.resolve("manifest.mpd"));
        assertTrue(manifest.contains("<BaseURL serviceLocation=\"cdn-a\">cdn-a/</BaseURL>\n  <BaseURL "
                + "serviceLocation=\"cdn-b\">cdn-b/</BaseURL>"), manifest);
        assertTrue(manifest.contains("<ContentSteering defaultServiceLocation=\"cdn-a\" queryBeforeStart=\"true\">"
                + "https://steering.example.com/manifest.json</ContentSteering>\n</MPD>"), manifest);
        // the first pathway gone, the DASH demuxer takes the second: the base URLs are alternatives
        try (var files = Files.list(directory.resolve("cdn-a"))) {
            for (var file : files.toList()) {
                Files.delete(file);
            }
        }
        try (var demuxer = DashDemuxer.open(directory.resolve("manifest.mpd"))) {
            var read = Presentations.streams(demuxer).stream().filter(stream -> stream.track().kind()
                    == TrackKind.VIDEO).findFirst().orElseThrow();
            assertEquals(Presentations.source(input, TrackKind.VIDEO).packets().size(), read.packets().size());
        }
        // ffmpeg plays the master playlist of the second pathway
        Files.delete(directory.resolve("cdn-a"));
        Files.writeString(directory.resolve("b.m3u8"), text.lines().filter(line -> !line.contains("cdn-a"))
                .reduce("", (all, line) -> all + line + "\n"));
        assertTrue(Presentations.packets(directory.resolve("b.m3u8")) >= Presentations.packets(input));
        assertThrows(IllegalArgumentException.class, () -> new ContentSteering.Pathway("a b", "x/"));
        assertThrows(IllegalArgumentException.class, () -> new ContentSteering.Pathway("a", "x"));
        assertThrows(IllegalArgumentException.class, () -> ContentSteering.of("s", List.of()));
        assertThrows(IllegalArgumentException.class, () -> ContentSteering.of("s", List.of(
                new ContentSteering.Pathway("a", "x/"), new ContentSteering.Pathway("a", "y/"))));
    }

    @Test
    @DisplayName("signal the closed captions of the caption-inspector vector, whose caption data the segments keep")
    void closedCaptions() throws Exception {
        var input = Conformance.vector("caption-inspector-BigBuckBunny_256x144-24fps.ts");
        var directory = Presentations.directory("signalling-captions");
        // the channels and services the vector's reference files list (C1.608, C3.608, S1.708 to S6.708)
        var services = new ArrayList<ClosedCaptionService>();
        services.add(ClosedCaptionService.cea608(1).withLanguage("eng").asDefault());
        services.add(ClosedCaptionService.cea608(3).withLabel("Channel 3"));
        for (var service = 1; service <= 6; service++) {
            services.add(ClosedCaptionService.cea708(service).withLanguage("en"));
        }
        Presentations.pack(directory, PackagingOptions.cmaf().toBuilder().segmentMicros(4_000_000).build(), List.of(
                new Presentations.Input(input, builder -> builder.name("v").closedCaptions(services))));
        var master = directory.resolve("master.m3u8");
        Validators.assertValidHls(master);
        Validators.assertValidDash(directory.resolve("manifest.mpd"));
        var text = Presentations.text(master);
        var media = lines(text, "#EXT-X-MEDIA:TYPE=CLOSED-CAPTIONS");
        assertEquals(8, media.size(), text);
        assertEquals("#EXT-X-MEDIA:TYPE=CLOSED-CAPTIONS,GROUP-ID=\"cc_v\",NAME=\"CC1\",LANGUAGE=\"en\",DEFAULT=YES,"
                + "AUTOSELECT=YES,INSTREAM-ID=\"CC1\"", media.get(0));
        assertEquals("#EXT-X-MEDIA:TYPE=CLOSED-CAPTIONS,GROUP-ID=\"cc_v\",NAME=\"Channel 3\",DEFAULT=NO,"
                + "AUTOSELECT=YES,INSTREAM-ID=\"CC3\"", media.get(1));
        assertEquals("#EXT-X-MEDIA:TYPE=CLOSED-CAPTIONS,GROUP-ID=\"cc_v\",NAME=\"SERVICE6\",LANGUAGE=\"en\","
                + "DEFAULT=NO,AUTOSELECT=YES,INSTREAM-ID=\"SERVICE6\"", media.get(7));
        assertTrue(lines(text, "#EXT-X-STREAM-INF:").getFirst().contains(",CLOSED-CAPTIONS=\"cc_v\""), text);
        try (var demuxer = Presentations.hls(master)) {
            assertEquals(Optional.of("cc_v"), demuxer.variants().getFirst().closedCaptionsGroup());
        }
        var manifest = Presentations.text(directory.resolve("manifest.mpd"));
        assertTrue(manifest.contains("<Accessibility schemeIdUri=\"urn:scte:dash:cc:cea-608:2015\" "
                + "value=\"CC1=eng;CC3\"/>"), manifest);
        assertTrue(manifest.contains("<Accessibility schemeIdUri=\"urn:scte:dash:cc:cea-708:2015\" "
                + "value=\"1=lang:eng;2=lang:eng;3=lang:eng;4=lang:eng;5=lang:eng;6=lang:eng\"/>"), manifest);
        // the caption data travels with the video, frame for frame: Smalt reads the same cc_data back
        var original = Presentations.source(input, TrackKind.VIDEO);
        try (var demuxer = Presentations.hls(master)) {
            var read = Presentations.streams(demuxer).stream().filter(stream -> stream.track().kind()
                    == TrackKind.VIDEO).findFirst().orElseThrow();
            assertEquals(original.packets().size(), read.packets().size());
            var captioned = 0;
            for (var index = 0; index < read.packets().size(); index++) {
                var expected = ClosedCaptions.ccData(original.track(), original.packets().get(index));
                var actual = ClosedCaptions.ccData(read.track(), read.packets().get(index));
                assertArrayEquals(expected, actual, "cc_data of frame " + index);
                captioned += expected != null && expected.length > 0 ? 1 : 0;
            }
            assertTrue(captioned > 0, "the vector carries captions");
        }
        // and ffmpeg finds caption side data on as many frames of the packaged video as of the vector's
        assertEquals(captionFrames(input), captionFrames(directory.resolve("v_video.m3u8")));
        // captions need a variant with video that carries them
        var audio = Presentations.audio(440, "eng");
        assertThrows(IllegalArgumentException.class, () -> Presentations.pack(Presentations.directory(
                        "signalling-captions-audio"), PackagingOptions.cmaf(), List.of(new Presentations.Input(audio,
                        builder -> builder.name("a").closedCaptions(List.of(ClosedCaptionService.cea608(1)))))));
        assertThrows(IllegalArgumentException.class, () -> Rendition.builder(MediaSource.of(new byte[0])).kind(Rendition.Kind.AUDIO)
                .closedCaptions(List.of(ClosedCaptionService.cea608(1))).build());
        assertThrows(IllegalArgumentException.class, () -> Rendition.builder(MediaSource.of(new byte[0]))
                .closedCaptions(List.of(ClosedCaptionService.cea608(1), ClosedCaptionService.cea608(1))).build());
        assertThrows(IllegalArgumentException.class, () -> ClosedCaptionService.cea608(5));
        assertThrows(IllegalArgumentException.class, () -> ClosedCaptionService.cea708(64));
    }

    /** Counts the video frames ffprobe finds ATSC A/53 caption side data on. */
    private static int captionFrames(Path file) throws IOException {
        Oracle.assume(Oracle.Tool.FFPROBE);
        var output = new String(Oracle.run(Oracle.Tool.FFPROBE, Duration.ofMinutes(5), List.of("-v", "error",
                "-select_streams", "v", "-show_entries", "frame=pts:side_data=side_data_type", "-of", "compact",
                file.toString())), StandardCharsets.UTF_8);
        var matcher = Pattern.compile("Closed Captions").matcher(output);
        var count = 0;
        while (matcher.find()) {
            count++;
        }
        return count;
    }
}
