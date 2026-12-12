package com.github.auties00.smalt.container.ts;

import com.github.auties00.smalt.container.ContainerProbe;
import com.github.auties00.smalt.container.MuxSupport;
import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.internal.tags.TsDescriptors;
import com.github.auties00.smalt.io.MediaSink;
import com.github.auties00.smalt.io.MediaSource;
import com.github.auties00.smalt.metadata.MediaTags;
import com.github.auties00.smalt.metadata.StandardTag;
import com.github.auties00.smalt.metadata.TagEditor;
import com.github.auties00.smalt.metadata.TagWriteResult;
import com.github.auties00.smalt.testkit.Conformance;
import com.github.auties00.smalt.testkit.Fixtures;
import com.github.auties00.smalt.testkit.Oracle;
import com.github.auties00.smalt.testkit.validate.Validators;
import com.github.auties00.smalt.track.AudioTrack;
import com.github.auties00.smalt.track.Packet;
import com.github.auties00.smalt.track.Track;
import com.github.auties00.smalt.track.TrackKind;
import com.github.auties00.smalt.track.VideoTrack;
import java.io.IOException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Covers the multi-program transport streams {@link TsMuxer} writes and the DVB service description table (ETSI EN
 * 300 468 clause 5.2.3) it writes, {@link TsDemuxer} reads and the tag editor rewrites: checked with ffprobe's program
 * list and TSDuck's analysis, against the services of a broadcast capture and of the streams ffmpeg writes.
 */
@DisplayName("MPEG-TS programs and services")
class TsProgramsTest {
    /** An H.264 and AAC stream ffmpeg wrote, with its default service (Service01 by FFmpeg). */
    static Path av() throws IOException {
        return TsTesting.av("ts", 2, List.of("-c:v", "libx264", "-preset", "ultrafast", "-c:a", "aac", "-b:a", "64k",
                "-f", "mpegts"));
    }

    /** Returns the programs ffprobe lists: for each program number, its tags and the PIDs of its streams. */
    static Map<Integer, Map<String, String>> ffprobePrograms(Path file) throws IOException {
        var output = new String(Oracle.run(Oracle.Tool.FFPROBE, Duration.ofMinutes(1), List.of("-v", "error",
                "-show_entries", "program=program_id,pmt_pid,pcr_pid:program_tags:program_stream=id", "-of", "compact",
                file.toString())), StandardCharsets.UTF_8);
        var programs = new LinkedHashMap<Integer, Map<String, String>>();
        Map<String, String> current = null;
        var inStream = false;
        for (var field : output.split("\\||\r?\n")) {
            if (field.equals("program")) {
                current = new LinkedHashMap<>();
                inStream = false;
            } else if (field.equals("stream")) {
                inStream = true;
            } else if (current != null && field.indexOf('=') > 0) {
                var key = field.substring(0, field.indexOf('='));
                var value = field.substring(field.indexOf('=') + 1);
                if (inStream && key.equals("id")) {
                    current.merge("streams", String.valueOf(Integer.decode(value)), (a, b) -> a + "," + b);
                } else if (!inStream) {
                    current.put(key, value);
                    if (key.equals("program_id")) {
                        programs.put(Integer.parseInt(value), current);
                    }
                }
            }
        }
        return programs;
    }

    @Nested
    @DisplayName("service description table")
    class Services {
        @Test
        @DisplayName("reads the service name and provider of a broadcast capture as ffprobe does")
        void readsCapture() throws IOException, MediaException, InterruptedException {
            var file = Conformance.vector("fate-mpegts-mpegts_sdt_data_stream.ts");
            var programs = ffprobePrograms(file);
            try (var demuxer = new TsDemuxer(MediaSource.of(Fixtures.read(file)))) {
                var expected = programs.get(demuxer.program().number());
                assertEquals(expected.get("tag:service_name"), demuxer.metadata().get("title"));
                assertEquals(expected.get("tag:service_provider"), demuxer.metadata().get("publisher"));
                // the service_name_length of the capture is 13: its last byte, 'd', opens the next descriptor
                assertEquals("NPO Radio 1 D", demuxer.metadata().get("title"));
                assertEquals("CAIW Media", demuxer.metadata().get("publisher"));
            }
        }

        @Test
        @DisplayName("reads the default service ffmpeg writes")
        void readsFfmpeg() throws IOException, MediaException, InterruptedException {
            var file = TsTesting.av("ts", 1, List.of("-c:v", "libx264", "-preset", "ultrafast", "-c:a", "aac",
                    "-metadata", "service_name=Café 中", "-metadata", "service_provider=Smalt tests",
                    "-f", "mpegts"));
            var expected = ffprobePrograms(file).values().iterator().next();
            try (var demuxer = new TsDemuxer(MediaSource.of(Fixtures.read(file)))) {
                assertEquals(expected.get("tag:service_name"), demuxer.metadata().get("title"));
                assertEquals("Café 中", demuxer.metadata().get("title"));
                assertEquals("Smalt tests", demuxer.metadata().get("publisher"));
            }
        }

        @Test
        @DisplayName("writes the title and publisher as the service ffprobe and TSDuck read")
        void writes() throws Exception {
            var source = MuxSupport.demux(Fixtures.read(av()));
            var tags = MediaTags.builder().set(StandardTag.TITLE, "Café $5 中文")
                    .set(StandardTag.PUBLISHER, "Smalt").build();
            var output = MuxSupport.toMemory(source.tracks(), source.order(), sink -> {
                var muxer = new TsMuxer(sink);
                muxer.setTags(tags);
                return muxer;
            });
            var file = TsTesting.save("service.ts", output);
            var program = ffprobePrograms(file).get(1);
            assertEquals("Café $5 中文", program.get("tag:service_name"));
            assertEquals("Smalt", program.get("tag:service_provider"));
            try (var demuxer = new TsDemuxer(MediaSource.of(output))) {
                assertEquals(Map.of("title", "Café $5 中文", "publisher", "Smalt"), demuxer.metadata());
            }
            var sections = sdtSections(output);
            assertTrue(sections.size() > 1, "the table repeats with the program tables");
            var service = TsDescriptors.sdtService(sections.getFirst(), 1);
            assertEquals(TsDescriptors.TELEVISION_SERVICE, service.type());
            Oracle.assertFfmpegDecodes(file);
        }

        @Test
        @DisplayName("writes no service description table without a title or publisher")
        void noTable() throws Exception {
            var source = MuxSupport.demux(Fixtures.read(av()));
            var output = MuxSupport.toMemory(source.tracks(), source.order(), TsMuxer::new);
            assertTrue(sdtSections(output).isEmpty());
            try (var demuxer = new TsDemuxer(MediaSource.of(output))) {
                assertTrue(demuxer.metadata().isEmpty());
            }
        }

        @Test
        @DisplayName("rejects a service that PID 0x11 or the descriptor length cannot hold")
        void rejects() throws IOException, MediaException.Malformed, MediaException.Unsupported, MediaException,
                MediaException.CapacityExceeded, InterruptedException {
            var source = MuxSupport.demux(Fixtures.read(av()));
            var named = MediaTags.builder().set(StandardTag.TITLE, "Name").build();
            try (var muxer = new TsMuxer(MediaSink.memory(), TsMuxerOptions.builder().firstPid(0x11).build())) {
                muxer.addTrack(source.tracks().getFirst());
                assertThrows(IllegalArgumentException.class, () -> muxer.setTags(named));
            }
            try (var muxer = new TsMuxer(MediaSink.memory(), TsMuxerOptions.builder().firstPid(0x10).build())) {
                muxer.setTags(named);
                muxer.addTrack(source.tracks().getFirst());
                assertThrows(IllegalArgumentException.class, () -> muxer.addTrack(source.tracks().get(1)));
            }
            try (var muxer = new TsMuxer(MediaSink.memory())) {
                muxer.addTrack(source.tracks().getFirst());
                var long1 = MediaTags.builder().set(StandardTag.TITLE, "n".repeat(200))
                        .set(StandardTag.PUBLISHER, "p".repeat(60)).build();
                assertThrows(MediaException.CapacityExceeded.class, () -> muxer.setTags(long1));
            }
        }

        @Test
        @DisplayName("edits the service name and provider of an ffmpeg stream in place, changing only its table")
        void edits(@TempDir Path directory) throws Exception {
            var file = Files.copy(av(), directory.resolve("service.ts"));
            var before = Files.readAllBytes(file);
            var read = TagEditor.read(file);
            assertEquals("Service01", read.get(StandardTag.TITLE).orElseThrow());
            assertEquals("FFmpeg", read.get(StandardTag.PUBLISHER).orElseThrow());
            var edited = read.toBuilder().set(StandardTag.TITLE, "Rinominato è").set(StandardTag.PUBLISHER, "Smalt")
                    .set(StandardTag.COMMENT, "not stored").build();
            assertEquals(TagWriteResult.IN_PLACE, TagEditor.write(file, edited));
            var after = Files.readAllBytes(file);
            assertEquals(before.length, after.length);
            var changed = 0;
            for (var offset = 0; offset < before.length; offset += 188) {
                if (!java.util.Arrays.equals(before, offset, offset + 188, after, offset, offset + 188)) {
                    assertEquals(TsDescriptors.SDT_PID, TsTesting.pid(java.util.Arrays.copyOfRange(after, offset,
                            offset + 188)), "only service description packets change");
                    changed++;
                }
            }
            assertTrue(changed > 0);
            var program = ffprobePrograms(file).values().iterator().next();
            assertEquals("Rinominato è", program.get("tag:service_name"));
            assertEquals("Smalt", program.get("tag:service_provider"));
            var again = TagEditor.read(file);
            assertEquals("Rinominato è", again.get(StandardTag.TITLE).orElseThrow());
            assertEquals(TagWriteResult.UNCHANGED, TagEditor.write(file, again));
            Validators.assertValid(file);
        }

        @Test
        @DisplayName("rejects a title in a stream without a service description table, leaving it unchanged")
        void editWithoutTable(@TempDir Path directory) throws Exception {
            var source = MuxSupport.demux(Fixtures.read(av()));
            var file = directory.resolve("plain.ts");
            Files.write(file, MuxSupport.toMemory(source.tracks(), source.order(), TsMuxer::new));
            var before = Files.readAllBytes(file);
            var read = TagEditor.read(file);
            assertThrows(MediaException.Unsupported.class,
                    () -> TagEditor.write(file, read.toBuilder().set(StandardTag.TITLE, "Movie").build()));
            assertArrayEquals(before, Files.readAllBytes(file));
        }

        @Test
        @DisplayName("decodes the DVB character tables of EN 300 468 Annex A")
        void strings() {
            assertEquals("Plain", decode(bytes("Plain")));
            // ISO/IEC 6937: a non-spacing acute accent before the letter, then the currency sign and a fraction
            assertEquals("café ¤ ½", decode(new byte[]{'c', 'a', 'f', (byte) 0xC2, 'e', ' ',
                    (byte) 0xA8, ' ', (byte) 0xBD}));
            assertEquals("line\nbreak", decode(new byte[]{'l', 'i', 'n', 'e', (byte) 0x8A, (byte) 0x86, 'b', 'r',
                    'e', 'a', 'k', (byte) 0x87}));
            assertEquals("Мир", decode(new byte[]{0x01, (byte) 0xBC, (byte) 0xD8, (byte) 0xE0}));
            assertEquals("Γα", decode(new byte[]{0x10, 0x00, 0x07, (byte) 0xC3, (byte) 0xE1}));
            assertEquals("中文", decode(new byte[]{0x11, 0x4E, 0x2D, 0x65, (byte) 0x87}));
            var utf8 = TsDescriptors.dvbText("中文 $");
            assertEquals(0x15, utf8[0]);
            assertEquals("中文 $", decode(utf8));
            assertArrayEquals(bytes("ASCII only"), TsDescriptors.dvbText("ASCII only"));
            assertEquals("", decode(new byte[0]));
            assertEquals("", decode(new byte[]{0x15}));
        }

        private static String decode(byte[] bytes) {
            return TsDescriptors.dvbString(bytes, 0, bytes.length);
        }

        private static byte[] bytes(String text) {
            return text.getBytes(StandardCharsets.US_ASCII);
        }
    }

    @Nested
    @DisplayName("multi-program streams")
    class MultiProgram {
        /** Muxes the video and audio of {@link #av()} as program 10 and a second tone as program 20. */
        byte[] write(TsMuxerOptions options, boolean named) throws IOException, MediaException.Malformed,
                MediaException.CapacityExceeded, MediaException, MediaException.Unsupported,
                MediaException.LimitExceeded, InterruptedException {
            var first = MuxSupport.demux(Fixtures.read(av()));
            var second = MuxSupport.demux(Fixtures.read(TsTesting.tone("ts", 44_100, 2, 2, List.of("-c:a", "mp2",
                    "-f", "mpegts"))));
            var radio = second.tracks().getFirst();
            var renumbered = ((AudioTrack) radio).toBuilder().id(900).build();
            var packets = new ArrayList<Packet>(first.order());
            for (var packet : second.order()) {
                packets.add(packet.withTrackId(900));
            }
            packets.sort(java.util.Comparator.comparingLong(packet -> micros(packet, first, renumbered)));
            var sink = MediaSink.memory();
            try (var muxer = new TsMuxer(sink, options)) {
                for (var track : first.tracks()) {
                    muxer.addTrack(track, 10);
                }
                muxer.addTrack(renumbered, 20);
                if (named) {
                    muxer.setProgramTags(10, MediaTags.builder().set(StandardTag.TITLE, "Television")
                            .set(StandardTag.PUBLISHER, "Smalt").build());
                    muxer.setProgramTags(20, MediaTags.builder().set(StandardTag.TITLE, "Radio").build());
                }
                for (var element : packets) {
                    muxer.writePacket(element);
                }
                muxer.finish();
            }
            return sink.toByteArray();
        }

        private static long micros(Packet packet, ContainerProbe.Demuxed first, Track radio) {
            Track track = packet.trackId() == radio.id() ? radio
                    : first.tracks().stream().filter(t -> t.id() == packet.trackId()).findFirst().orElseThrow();
            return track.timeBase().toMicros(packet.dts() != Packet.NO_TIMESTAMP ? packet.dts() : packet.pts());
        }

        @Test
        @DisplayName("writes two programs that ffprobe, TSDuck and the demuxer each read with their own streams")
        void twoPrograms() throws IOException, MediaException, InterruptedException {
            var output = write(TsMuxerOptions.defaults(), true);
            var file = TsTesting.save("programs.ts", output);
            var programs = ffprobePrograms(file);
            assertEquals(List.of(10, 20), List.copyOf(programs.keySet()));
            assertEquals("Television", programs.get(10).get("tag:service_name"));
            assertEquals("Smalt", programs.get(10).get("tag:service_provider"));
            assertEquals("Radio", programs.get(20).get("tag:service_name"));
            assertEquals("4096", programs.get(10).get("pmt_pid"));
            assertEquals("4097", programs.get(20).get("pmt_pid"));
            assertEquals("256,257", programs.get(10).get("streams"));
            assertEquals("258", programs.get(20).get("streams"));
            assertEquals("256", programs.get(10).get("pcr_pid"), "the video carries the clock of its program");
            assertEquals("258", programs.get(20).get("pcr_pid"));
            var source = MuxSupport.demux(Fixtures.read(av()));
            try (var demuxer = new TsDemuxer(MediaSource.of(output))) {
                assertEquals(2, demuxer.programs().size());
                assertEquals(10, demuxer.program().number());
                assertEquals(List.of(TrackKind.VIDEO, TrackKind.AUDIO),
                        demuxer.tracks().stream().map(Track::kind).toList());
                assertEquals("Television", demuxer.metadata().get("title"));
            }
            var television = TsTesting.demux(output);
            MuxSupport.assertSamePayloads(source, television, Map.of(source.tracks().get(1).id(),
                    television.tracks().get(1).id()));
            var radioSource = MuxSupport.demux(Fixtures.read(TsTesting.tone("ts", 44_100, 2, 2,
                    List.of("-c:a", "mp2", "-f", "mpegts"))));
            try (var demuxer = new TsDemuxer(MediaSource.of(output), TsDemuxerOptions.builder().program(20).build())) {
                assertEquals("Radio", demuxer.metadata().get("title"));
                var radio = ContainerProbe.demuxAll(demuxer);
                assertEquals(1, radio.tracks().size());
                MuxSupport.assertSamePayloads(radioSource, radio, Map.of(radioSource.tracks().getFirst().id(),
                        radio.tracks().getFirst().id()));
            }
            Oracle.assertFfmpegDecodes(file);
        }

        @Test
        @DisplayName("keeps each program's clock reference within the interval, at a variable and a constant rate")
        void clocks() throws IOException, MediaException.Malformed, MediaException.CapacityExceeded, MediaException,
                InterruptedException {
            for (var options : List.of(TsMuxerOptions.defaults(), TsMuxerOptions.builder().muxRate(2_000_000).build(),
                    TsMuxerOptions.m2ts())) {
                var output = write(options, false);
                var size = options.packetFormat() == TsMuxerOptions.PacketFormat.M2TS ? 192 : 188;
                var last = new HashMap<Integer, Long>();
                for (var packet : TsTesting.packets(output, size, size - 188)) {
                    var pcr = TsTesting.pcr(packet);
                    if (pcr < 0) {
                        continue;
                    }
                    var pid = TsTesting.pid(packet);
                    var previous = last.put(pid, pcr);
                    if (previous != null) {
                        assertTrue(pcr >= previous, "the clock of PID " + pid + " runs forwards");
                        assertTrue(pcr - previous <= options.pcrIntervalMicros() * 27 + 27_000,
                                "PID " + pid + " clock gap " + (pcr - previous) + " with " + options);
                    }
                }
                assertEquals(java.util.Set.of(0x100, 0x102), last.keySet(), "one clock PID per program");
                TsTesting.save("programs-" + size + "-" + options.muxRate() + ".ts", output);
            }
        }

        @Test
        @DisplayName("ffmpeg copies the programs of a stream it reads and the demuxer reads ffmpeg's programs")
        void ffmpegRoundTrip() throws IOException, MediaException, InterruptedException {
            var file = TsTesting.save("programs-source.ts", write(TsMuxerOptions.defaults(), true));
            var copied = Fixtures.ffmpeg("ts", List.of("-i", file.toString()), List.of("-map", "0", "-c", "copy",
                    "-program", "program_num=5:title=Copy:st=0:st=1", "-program", "program_num=6:st=2",
                    "-f", "mpegts"));
            try (var demuxer = new TsDemuxer(MediaSource.of(Fixtures.read(copied)),
                    TsDemuxerOptions.builder().program(6).build())) {
                assertEquals(1, demuxer.tracks().size());
                assertEquals(TrackKind.AUDIO, demuxer.tracks().getFirst().kind());
            }
            try (var demuxer = new TsDemuxer(MediaSource.of(Fixtures.read(copied)),
                    TsDemuxerOptions.builder().program(5).build())) {
                assertEquals(2, demuxer.tracks().size());
                assertEquals("Copy", demuxer.metadata().get("title"));
            }
        }

        @Test
        @DisplayName("rejects program numbers and PID layouts a program association table cannot hold")
        void rejects() throws IOException, MediaException.Malformed, MediaException, InterruptedException {
            var source = MuxSupport.demux(Fixtures.read(av()));
            var video = (VideoTrack) source.tracks().getFirst();
            try (var muxer = new TsMuxer(MediaSink.memory())) {
                assertThrows(IllegalArgumentException.class, () -> muxer.addTrack(video, 0));
                assertThrows(IllegalArgumentException.class, () -> muxer.addTrack(video, 0x10000));
                assertThrows(IllegalArgumentException.class, () -> muxer.setProgramTags(3, MediaTags.empty()));
            }
            var options = TsMuxerOptions.builder().pmtPid(0x100).firstPid(0x101).build();
            try (var muxer = new TsMuxer(MediaSink.memory(), options)) {
                muxer.addTrack(video, 1);
                assertThrows(IllegalArgumentException.class, () -> muxer.addTrack(source.tracks().get(1), 2),
                        "the second map table would take the PID of the first stream");
            }
            var clash = TsMuxerOptions.builder().pmtPid(0x101).firstPid(0x100).build();
            try (var muxer = new TsMuxer(MediaSink.memory(), clash)) {
                muxer.addTrack(video, 1);
                assertThrows(IllegalArgumentException.class, () -> muxer.addTrack(source.tracks().get(1), 1),
                        "the second stream would take the PID of the map table");
            }
            assertNotEquals(0, source.tracks().size());
        }
    }

    /** Returns the service description sections of a stream of 188-byte packets, each section in one packet. */
    static List<byte[]> sdtSections(byte[] stream) {
        var sections = new ArrayList<byte[]>();
        for (var packet : TsTesting.packets(stream, 188, 0)) {
            if (TsTesting.pid(packet) == TsDescriptors.SDT_PID && (packet[1] & 0x40) != 0) {
                var length = 3 + ((packet[6] & 0x0F) << 8 | (packet[7] & 0xFF));
                sections.add(java.util.Arrays.copyOfRange(packet, 5, 5 + length));
            }
        }
        return sections;
    }
}
