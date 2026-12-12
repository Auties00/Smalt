package com.github.auties00.smalt.container.mp4;

import com.github.auties00.smalt.container.EventMessage;
import com.github.auties00.smalt.container.Segment;
import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.io.MediaSink;
import com.github.auties00.smalt.io.MediaSource;
import com.github.auties00.smalt.testkit.Conformance;
import com.github.auties00.smalt.testkit.Fixtures;
import com.github.auties00.smalt.testkit.Oracle;
import com.github.auties00.smalt.testkit.Scratch;
import com.github.auties00.smalt.testkit.validate.Validators;
import com.github.auties00.smalt.track.Packet;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Covers the DASH event message boxes ({@code emsg}, ISO/IEC 23009-1 clause 5.10.3.3) of fragmented MP4: reading
 * the version 0 and version 1 boxes of AndroidX Media3's DASH test streams as Media3's own playback dumps report
 * them, and the SCTE-35 boxes of DASH-IF livesim2 against the splice information they carry; writing them with
 * {@link FragmentedMp4Muxer}, byte for byte as livesim2 and Media3's streams hold them, into the segment their time
 * falls in, read back by {@link Mp4Demuxer} and by ffmpeg, which must still decode every frame of the file.
 */
@DisplayName("MP4 event messages")
class Mp4EventMessageTest {
    /** One event of a Media3 playback dump: its time, scheme, identifier, duration and value. */
    private record DumpedEvent(long presentationMicros, String scheme, long id, long durationMillis, String value) {
    }

    private static byte[] bytes(Path file) throws IOException {
        return Files.readAllBytes(file);
    }

    private static byte[] join(String... vectors) throws IOException {
        var out = new ByteArrayOutputStream();
        for (var vector : vectors) {
            out.writeBytes(bytes(Conformance.vector(vector)));
        }
        return out.toByteArray();
    }

    private static List<EventMessage> events(byte[] file) throws IOException, MediaException, InterruptedException {
        try (var source = MediaSource.of(file); var demuxer = new Mp4Demuxer(source)) {
            while (demuxer.read() != null) {
                // the events of every fragment are read with it
            }
            return demuxer.eventMessages();
        }
    }

    private static List<EventMessage> streamedEvents(byte[] file) throws IOException, MediaException,
            InterruptedException {
        try (var stream = new ByteArrayInputStream(file); var source = MediaSource.of(stream, file.length);
             var demuxer = new Mp4Demuxer(source)) {
            var packets = 0;
            while (demuxer.read() != null) {
                packets++;
            }
            assertTrue(packets > 0, "the streamed file has packets");
            return demuxer.eventMessages();
        }
    }

    /** Reads the metadata entries Media3 reports for a stream, from its playback dump. */
    private static List<DumpedEvent> dumped(String dump) throws IOException {
        var text = new String(bytes(Conformance.vector(dump)), StandardCharsets.UTF_8);
        var matcher = Pattern.compile("presentationTimeUs = (\\d+)\\R\\s+entry\\[0] = EMSG: scheme=(.*?), id=(\\d+), "
                + "durationMs=(\\d+), value=(.*)").matcher(text);
        var events = new ArrayList<DumpedEvent>();
        while (matcher.find()) {
            events.add(new DumpedEvent(Long.parseLong(matcher.group(1)), matcher.group(2),
                    Long.parseLong(matcher.group(3)), Long.parseLong(matcher.group(4)), matcher.group(5).strip()));
        }
        assertTrue(!events.isEmpty(), "the dump " + dump + " lists events");
        return events;
    }

    private static void assertDumped(List<DumpedEvent> expected, List<EventMessage> events) {
        assertEquals(expected.size(), events.size(), "events");
        for (var index = 0; index < events.size(); index++) {
            var event = events.get(index);
            var want = expected.get(index);
            assertEquals(want.presentationMicros(), event.presentationMicros(), "time of event " + index);
            assertEquals(want.scheme(), event.schemeIdUri(), "scheme of event " + index);
            assertEquals(want.id(), event.id(), "id of event " + index);
            assertEquals(want.value(), event.value(), "value of event " + index);
            // Media3 reports the duration in whole milliseconds, truncated
            assertEquals(want.durationMillis(), event.duration() * 1000 / event.timescale(),
                    "duration of event " + index);
        }
    }

    @Test
    @DisplayName("places Media3's version 0 boxes at the earliest presentation time of their segment's sidx")
    void media3VersionZero() throws IOException, MediaException, InterruptedException {
        var file = join("media3-dash-multi-segment-with-emsg0-segment_init.mp4",
                "media3-dash-multi-segment-with-emsg0-segment_1.m4s",
                "media3-dash-multi-segment-with-emsg0-segment_2.m4s");
        var expected = dumped("media3-dash-multi-segment-with-emsg0.dump");
        assertDumped(expected, events(file));
        assertDumped(expected, streamedEvents(file));
        for (var event : events(file)) {
            assertArrayEquals("v0_fragment_mark".getBytes(StandardCharsets.US_ASCII), event.messageData());
            assertEquals(30_000, event.timescale());
        }
    }

    @Test
    @DisplayName("reads Media3's version 1 boxes as its playback dump reports them, and writes them back byte for byte")
    void media3VersionOne() throws IOException, MediaException, InterruptedException {
        var file = bytes(Conformance.vector("media3-dash-multi-segment-with-emsg1-video.mp4"));
        var expected = dumped("media3-dash-multi-segment-with-emsg1.dump");
        var events = events(file);
        assertDumped(expected, events);
        assertDumped(expected, streamedEvents(file));
        assertArrayEquals("Frag1_Data".getBytes(StandardCharsets.US_ASCII), events.get(0).messageData());
        assertArrayEquals("Frag2_Data".getBytes(StandardCharsets.US_ASCII), events.get(1).messageData());
        for (var index = 0; index < events.size(); index++) {
            assertArrayEquals(box(file, index), events.get(index).toBox(), "emsg " + index + " written back");
        }
        // the manifest of the stream declares the scheme and value of its in-band events
        var manifest = new String(bytes(Conformance.vector("media3-dash-multi-segment-with-emsg1-manifest.mpd")),
                StandardCharsets.UTF_8);
        assertTrue(manifest.contains("<InbandEventStream schemeIdUri=\"" + events.getFirst().schemeIdUri()
                + "\" value=\"" + events.getFirst().value() + "\"/>"));
    }

    @Test
    @DisplayName("reads livesim2's SCTE-35 box as the splice_insert it carries times it, and writes it back byte for byte")
    void livesimScte35() throws IOException, MediaException, InterruptedException {
        var file = join("dash-livesim2-scte35_2-testpic_2s-V300-init.mp4",
                "dash-livesim2-scte35_2-testpic_2s-V300-897817501.m4s");
        var events = events(file);
        assertEquals(1, events.size());
        var event = events.getFirst();
        var manifest = new String(bytes(Conformance.vector("dash-livesim2-scte35_2-testpic_2s-Manifest.mpd")),
                StandardCharsets.UTF_8);
        assertTrue(manifest.contains("<InbandEventStream schemeIdUri=\"" + event.schemeIdUri() + "\">"),
                "the scheme the manifest declares in band: " + event.schemeIdUri());
        assertEquals("", event.value());
        assertEquals(90_000, event.timescale());
        // ANSI/SCTE 35 splice_info_section: a splice_insert whose splice_event_id is the event's identifier, whose
        // 33-bit pts_time is the event time modulo 2^33 on the 90 kHz clock, and whose break_duration is its duration
        var section = ByteBuffer.wrap(event.messageData());
        assertEquals(0xFC, section.get(0) & 0xFF, "table_id");
        var commandAt = 14;
        assertEquals(5, section.get(13) & 0xFF, "splice_command_type splice_insert");
        assertEquals(event.id(), section.getInt(commandAt) & 0xFFFFFFFFL, "splice_event_id");
        var flags = section.get(commandAt + 5) & 0xFF;
        assertEquals(0xE0, flags & 0xE0, "out of network, program splice, with a duration");
        var time = commandAt + 6;
        assertEquals(0x80, section.get(time) & 0x80, "time_specified_flag");
        var pts = (section.get(time) & 1L) << 32 | section.getInt(time + 1) & 0xFFFFFFFFL;
        assertEquals(event.presentationTime() & ((1L << 33) - 1), pts, "pts_time");
        var breakDuration = (section.get(time + 5) & 1L) << 32 | section.getInt(time + 6) & 0xFFFFFFFFL;
        assertEquals(event.duration(), breakDuration, "break_duration");
        assertArrayEquals(box(file, 0), event.toBox(), "emsg written back");
    }

    /** Returns the bytes of the n-th top-level emsg box of a file. */
    private static byte[] box(byte[] file, int number) {
        var buffer = ByteBuffer.wrap(file);
        var seen = 0;
        for (var offset = 0; offset + 8 <= file.length; ) {
            var size = buffer.getInt(offset);
            if (buffer.getInt(offset + 4) == 0x656D7367 && seen++ == number) {
                return Arrays.copyOfRange(file, offset, offset + size);
            }
            offset += size;
        }
        throw new AssertionError("no emsg " + number);
    }

    @Test
    @DisplayName("rejects malformed boxes and out-of-range events")
    void malformed() {
        var valid = EventMessage.of("urn:test", "1", 1000, 5, 10, 7, new byte[]{1, 2}).toBox();
        assertEquals(EventMessage.of("urn:test", "1", 1000, 5, 10, 7, new byte[]{1, 2}),
                EventMessage.parse(valid, 0, 1));
        var shorter = Arrays.copyOf(valid, valid.length - 1);
        ByteBuffer.wrap(shorter).putInt(0, shorter.length);
        assertArrayEquals(new byte[]{1}, EventMessage.parse(shorter, 0, 1).messageData(), "a shorter message");
        var truncated = Arrays.copyOf(valid, valid.length - 4);
        ByteBuffer.wrap(truncated).putInt(0, truncated.length);
        assertThrows(IllegalArgumentException.class, () -> EventMessage.parse(truncated, 0, 1),
                "a value without its terminator");
        var resized = valid.clone();
        ByteBuffer.wrap(resized).putInt(0, resized.length + 1);
        assertThrows(IllegalArgumentException.class, () -> EventMessage.parse(resized, 0, 1), "a box size beyond "
                + "the bytes");
        var unterminated = valid.clone();
        for (var index = 32; index < unterminated.length; index++) {
            unterminated[index] = 'x';
        }
        assertThrows(IllegalArgumentException.class, () -> EventMessage.parse(unterminated, 0, 1));
        var version2 = valid.clone();
        version2[8] = 2;
        assertThrows(IllegalArgumentException.class, () -> EventMessage.parse(version2, 0, 1));
        var zeroTimescale = valid.clone();
        ByteBuffer.wrap(zeroTimescale).putInt(12, 0);
        assertThrows(IllegalArgumentException.class, () -> EventMessage.parse(zeroTimescale, 0, 1));
        assertThrows(IllegalArgumentException.class, () -> EventMessage.parse(Arrays.copyOf(valid, 20), 0, 1));
        assertThrows(IllegalArgumentException.class, () -> EventMessage.of("", "", 1, 0, 0, 0, new byte[0]));
        assertThrows(IllegalArgumentException.class, () -> EventMessage.of("a\0b", "", 1, 0, 0, 0, new byte[0]));
        assertThrows(IllegalArgumentException.class, () -> EventMessage.of("urn:x", "", 0, 0, 0, 0, new byte[0]));
        assertThrows(IllegalArgumentException.class,
                () -> EventMessage.of("urn:x", "", 1L << 32, 0, 0, 0, new byte[0]));
        assertThrows(IllegalArgumentException.class, () -> EventMessage.of("urn:x", "", 1, -1, 0, 0, new byte[0]));
        assertThrows(IllegalArgumentException.class, () -> EventMessage.of("urn:x", "", 1, 0, 1L << 32, 0,
                new byte[0]));
        assertThrows(IllegalArgumentException.class, () -> EventMessage.of("urn:x", "", 1, 0, 0, -1, new byte[0]));
    }

    @Test
    @DisplayName("skips a box that does not parse and keeps reading the media")
    void skipsMalformedBox() throws IOException, MediaException, InterruptedException {
        var file = bytes(Conformance.vector("media3-dash-multi-segment-with-emsg1-video.mp4"));
        var damaged = file.clone();
        var first = indexOf(damaged, "emsg") - 4;
        damaged[first + 8] = 7;
        var events = events(damaged);
        assertEquals(1, events.size(), "the second event survives");
        assertEquals(2, events.getFirst().id());
    }

    private static int indexOf(byte[] data, String type) {
        var pattern = type.getBytes(StandardCharsets.US_ASCII);
        outer:
        for (var index = 0; index + pattern.length <= data.length; index++) {
            for (var at = 0; at < pattern.length; at++) {
                if (data[index + at] != pattern[at]) {
                    continue outer;
                }
            }
            return index;
        }
        throw new AssertionError("no " + type);
    }

    /** Returns an ffmpeg-made H.264 encode of 4 seconds at 30 frames per second, a key frame every half second. */
    private static Path encode() throws IOException {
        return Fixtures.ffmpeg("mp4", List.of("-f", "lavfi", "-i", "testsrc2=size=160x120:rate=30:duration=4"),
                List.of("-c:v", "libx264", "-g", "15", "-keyint_min", "15", "-sc_threshold", "0", "-bf", "2"));
    }

    private static List<EventMessage> testEvents() {
        return List.of(
                EventMessage.of("urn:scte:scte35:2013:bin", "", 90_000, 90_000 * 3 / 4, 90_000, 1,
                        HexFormat.of().parseHex("fc302500000000000000fff014056b0737427fefff18d29320fe000dbba00000"
                                + "00000000630264f0")),
                EventMessage.of("https://aomedia.org/emsg/ID3", "", 1000, 1700, EventMessage.UNKNOWN_DURATION, 2,
                        "ID3\u0004".getBytes(StandardCharsets.ISO_8859_1)),
                EventMessage.of("urn:mpeg:dash:event:callback:2015", "1", 30, 89, 0, 3, new byte[0]),
                EventMessage.of("urn:test", "late", 1000, 9_000, 10, 4, new byte[]{9}));
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"segments", "file", "indexed"})
    @DisplayName("writes each event before the moof of the fragment its time falls in, read back as written")
    void writes(String layout) throws IOException, MediaException, MediaException.Malformed, InterruptedException {
        var input = encode();
        var segments = new ArrayList<byte[]>();
        var starts = new ArrayList<long[]>();
        var file = MediaSink.memory();
        var options = switch (layout) {
            case "indexed" -> FragmentedMp4MuxerOptions.dashOnDemand();
            case "segments" -> FragmentedMp4MuxerOptions.cmaf().toBuilder()
                    .segmentIndex(FragmentedMp4MuxerOptions.SegmentIndex.PER_FRAGMENT).build();
            default -> FragmentedMp4MuxerOptions.cmaf().toBuilder().randomAccessIndex(true).build();
        };
        options = options.toBuilder().fragmentMicros(1_000_000).build();
        var events = testEvents();
        try (var source = MediaSource.of(input); var demuxer = new Mp4Demuxer(source)) {
            var sinks = new ArrayList<MediaSink>();
            var muxer = layout.equals("segments") ? new FragmentedMp4Muxer((Segment segment) -> {
                var sink = MediaSink.memory();
                sinks.add(sink);
                starts.add(new long[]{segment.startMicros(), segment.durationMicros(), segment.kind() == Segment.Kind.INIT
                        ? 1 : 0});
                return new MediaSink() {
                    @Override
                    public void write(ByteBuffer data) {
                        sink.write(data);
                    }

                    @Override
                    public long position() {
                        return sink.position();
                    }

                    @Override
                    public void position(long position) {
                        throw new UnsupportedOperationException("a streaming segment");
                    }

                    @Override
                    public boolean isSeekable() {
                        return false;
                    }

                    @Override
                    public void close() {
                        segments.add(sink.toByteArray());
                    }
                };
            }, options) : new FragmentedMp4Muxer(file, options);
            try (muxer) {
                for (var element : demuxer.tracks()) {
                    muxer.addTrack(element);
                }
                // the first three events are known ahead of time, the last arrives after its time has passed
                events.subList(0, 3).forEach(muxer::addEventMessage);
                Packet packet;
                var late = false;
                while ((packet = demuxer.read()) != null) {
                    muxer.writePacket(packet);
                    if (!late && demuxer.tracks().getFirst().timeBase().toMicros(packet.pts()) > 3_200_000) {
                        muxer.addEventMessage(events.get(3));
                        late = true;
                    }
                }
                muxer.finish();
            }
        }
        byte[] whole;
        if (layout.equals("segments")) {
            var out = new ByteArrayOutputStream();
            for (var element : segments) {
                out.writeBytes(element);
            }
            whole = out.toByteArray();
            // each event opens the media segment its time falls in, after the styp and sidx; the late one opens the
            // first segment written after it was added
            for (var index = 0; index < events.size(); index++) {
                var event = events.get(index);
                var holder = -1;
                for (var segment = 1; segment < segments.size(); segment++) {
                    if (contains(segments.get(segment), event.toBox())) {
                        holder = segment;
                    }
                }
                assertTrue(holder > 0, "event " + index + " is written");
                var start = starts.get(holder)[0];
                var end = start + starts.get(holder)[1];
                if (index < 3) {
                    assertTrue(event.presentationMicros() >= start && event.presentationMicros() < end
                            || holder == segments.size() - 1 && event.presentationMicros() >= start,
                            "event " + index + " at " + event.presentationMicros() + " us in segment " + start + "-" + end);
                } else {
                    assertTrue(start >= 3_000_000 && start <= 3_700_000, "the late event opens the next segment: "
                            + start);
                }
                var order = FragmentedMp4MuxerTest.boxes(segments.get(holder)).stream()
                        .map(FragmentedMp4MuxerTest.Box::type).toList();
                assertEquals(List.of("styp", "sidx"), order.subList(0, 2), "segment layout " + order);
                assertTrue(order.indexOf("emsg") < order.indexOf("moof"), "emsg before moof: " + order);
            }
        } else {
            whole = file.toByteArray();
        }
        var written = Scratch.share(Scratch.directory("mp4-event-messages").resolve(layout + ".mp4"), whole);
        Validators.assertValidIsoBmff(written);
        assertEquals(events, sortedById(events(whole)), "events read back");
        assertEquals(events, sortedById(streamedEvents(whole)), "events streamed back");
        // ffmpeg reads past the event message boxes and decodes every frame
        Oracle.assume(Oracle.Tool.FFPROBE);
        var frames = new String(Oracle.run(Oracle.Tool.FFPROBE, Duration.ofMinutes(1), List.of("-v", "error",
                "-count_frames", "-select_streams", "v:0", "-show_entries", "stream=nb_read_frames", "-of", "csv=p=0",
                written.toString())), StandardCharsets.UTF_8).strip();
        assertEquals("120", frames, "frames ffprobe decodes");
    }

    private static List<EventMessage> sortedById(List<EventMessage> events) {
        return events.stream().sorted(java.util.Comparator.comparingLong(EventMessage::id)).toList();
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
    @DisplayName("starts a new fragment where asked, whatever the fragment duration")
    void startFragment() throws IOException, MediaException, MediaException.Malformed, InterruptedException {
        var input = encode();
        var starts = new ArrayList<Long>();
        try (var source = MediaSource.of(input); var demuxer = new Mp4Demuxer(source)) {
            var muxer = new FragmentedMp4Muxer((Segment segment) -> {
                if (segment.kind() == Segment.Kind.MEDIA) {
                    starts.add(segment.startMicros());
                }
                return MediaSink.memory();
            }, FragmentedMp4MuxerOptions.cmaf().toBuilder().fragmentMicros(10_000_000).build());
            try (muxer) {
                for (var element : demuxer.tracks()) {
                    muxer.addTrack(element);
                }
                Packet packet;
                while ((packet = demuxer.read()) != null) {
                    if (packet.keyframe() && demuxer.tracks().getFirst().timeBase().toMicros(packet.pts()) == 1_500_000) {
                        muxer.startFragment();
                    }
                    muxer.writePacket(packet);
                }
                muxer.finish();
            }
        }
        assertEquals(List.of(0L, 1_500_000L), starts, "fragments of ten seconds, cut at 1.5 s");
    }
}
