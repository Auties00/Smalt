package com.github.auties00.smalt.container.mp4;

import com.github.auties00.smalt.audio.AudioReader;
import com.github.auties00.smalt.audio.ChannelLayout;
import com.github.auties00.smalt.container.PcmPackets;
import com.github.auties00.smalt.container.MuxSupport;
import com.github.auties00.smalt.container.matroska.MatroskaMuxer;
import com.github.auties00.smalt.io.MediaSink;
import com.github.auties00.smalt.io.MediaSource;
import com.github.auties00.smalt.testkit.Conformance;
import com.github.auties00.smalt.testkit.Oracle;
import com.github.auties00.smalt.testkit.Packets;
import com.github.auties00.smalt.track.Codec;
import com.github.auties00.smalt.track.Packet;
import com.github.auties00.smalt.track.Rational;
import com.github.auties00.smalt.track.Track;
import com.github.auties00.smalt.track.VideoTrack;
import com.github.auties00.smalt.transcode.AudioTranscodeOptions;
import com.github.auties00.smalt.transcode.OutputContainer;
import com.github.auties00.smalt.transcode.TranscodeOptions;
import com.github.auties00.smalt.transcode.Transcoder;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

import static com.github.auties00.smalt.container.mp4.Mp4AudioEditGapTest.MEDIA;
import static com.github.auties00.smalt.container.mp4.Mp4AudioEditGapTest.RATE;
import static com.github.auties00.smalt.container.mp4.Mp4AudioEditGapTest.media;
import static com.github.auties00.smalt.container.mp4.Mp4AudioEditGapTest.pcmFile;
import static com.github.auties00.smalt.container.mp4.Mp4AudioEditGapTest.read;
import static com.github.auties00.smalt.container.mp4.Mp4EditListTest.elst;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * Holds the zero, the start and the end of tracks to one meaning: times count from time zero of the presentation, and
 * a duration is the time a track ends. Files that start late, edits that say little or nothing about the end, and
 * fragments that a stream has not reached yet; the samples are PCM whose values tell their place, and ffprobe judges
 * the files written.
 */
@DisplayName("zero, start and end of tracks")
class TrackTimesTest {
    /** Ten seconds, the start of the late tracks. */
    private static final long LATE = 10L * RATE;

    private static PcmPackets tone() throws Exception {
        return PcmPackets.tone(Codec.PCM_S16LE, RATE, ChannelLayout.STEREO, 2 * RATE);
    }

    private static List<Packet> late(List<Packet> packets, long by) {
        return packets.stream().map(packet -> packet.withTiming(packet.pts() + by, packet.dts() + by,
                packet.duration())).toList();
    }

    private static byte[] lateFragmented() throws Exception {
        var tone = tone();
        return MuxSupport.toMemory(List.of(tone.track()), late(tone.packets(), LATE),
                sink -> new FragmentedMp4Muxer(sink, FragmentedMp4MuxerOptions.defaults()));
    }

    private static MediaSource stream(byte[] data, boolean sized) {
        return MediaSource.of(new ByteArrayInputStream(data), sized ? data.length : -1);
    }

    private static List<Packet> demux(byte[] data) throws Exception {
        try (var demuxer = new Mp4Demuxer(MediaSource.of(data))) {
            return Packets.readAll(demuxer);
        }
    }

    /** The start of the first packet ffprobe presents and the end of the last one, in milliseconds, and their number. */
    private static long[] probed(byte[] data, String stream) throws Exception {
        Oracle.assume(Oracle.Tool.FFPROBE);
        var file = MuxSupport.save("times.mp4", data);
        var lines = new String(Oracle.run(Oracle.Tool.FFPROBE, Duration.ofMinutes(1), List.of("-v", "error",
                "-select_streams", stream, "-show_entries", "packet=pts_time,duration_time,flags", "-of", "csv=p=0",
                file.toString())), StandardCharsets.UTF_8).lines().map(String::strip).filter(line -> !line.isEmpty())
                .map(line -> line.split(",")).filter(fields -> !fields[2].contains("D")).toList();
        var start = lines.stream().mapToDouble(fields -> Double.parseDouble(fields[0])).min().orElseThrow();
        var end = lines.stream().mapToDouble(fields -> Double.parseDouble(fields[0]) + Double.parseDouble(fields[1]))
                .max().orElseThrow();
        return new long[]{Math.round(start * 1000), Math.round(end * 1000), lines.size()};
    }

    @Nested
    @DisplayName("a fragmented file that starts late")
    class LateStart {
        @Test
        @DisplayName("lasts until its last sample ends")
        void duration() throws Exception {
            try (var demuxer = new Mp4Demuxer(MediaSource.of(lateFragmented()))) {
                assertEquals(12_000_000, demuxer.durationMicros());
                assertEquals(12L * RATE, demuxer.tracks().getFirst().duration());
            }
        }

        @ParameterizedTest(name = "{0}")
        @EnumSource(value = OutputContainer.class, names = {"MP4", "MOV", "FRAGMENTED_MP4", "MATROSKA"})
        @DisplayName("keeps its end in a copy")
        void copied(OutputContainer container) throws Exception {
            var input = lateFragmented();
            var output = MediaSink.memory();
            Transcoder.transcode(MediaSource.of(input), output, TranscodeOptions.remux(container));
            var copy = output.toByteArray();
            assertEquals(read(input), read(copy));
            assertEquals(4L * RATE / 2, read(copy).size());
            var probed = probed(copy, "a:0");
            assertEquals(10_000, probed[0]);
            assertEquals(12_000, probed[1]);
        }

        @Test
        @DisplayName("loses nothing of sound whose first packet has a composition offset")
        void composedSound() throws Exception {
            var track = Mp4MuxerTest.aacTrack(1, 44_100, 2, 10 * 1024, 0);
            var packets = new ArrayList<Packet>();
            for (var index = 0; index < 10; index++) {
                packets.add(new Packet(1, new byte[]{1, 2, (byte) index}, Math.max(1, index) * 1024L, index * 1024L, 1024,
                        true));
            }
            var file = MuxSupport.toMemory(List.of(track), packets, Mp4Muxer::new);
            try (var demuxer = new Mp4Demuxer(MediaSource.of(file))) {
                assertEquals(track.duration(), demuxer.tracks().getFirst().duration());
                assertEquals(0, ((com.github.auties00.smalt.track.AudioTrack) demuxer.tracks().getFirst()).skipSamples());
            }
            assertEquals(packets.stream().map(Packet::pts).toList(), demux(file).stream().map(Packet::pts).toList());
        }
    }

    @Nested
    @DisplayName("fragments not read yet")
    class Unread {
        @ParameterizedTest(name = "{0}, length stated {1}")
        @CsvSource({"mpegff-a4-tone-fragmented.mp4, true", "mpegff-a4-tone-fragmented.mp4, false",
                "fate-mov-frag-recording-negative-cts.mov, true", "mpegff-21_segment.mp4, false",
                "mpegff-sample_group_static_group_frag.mp4, true", "taglib-no-tags.3g2, false"})
        @DisplayName("leave the end unknown, and every packet is read")
        void unknown(String name, boolean sized) throws Exception {
            var data = Files.readAllBytes(Conformance.vector(name));
            try (var file = new Mp4Demuxer(MediaSource.of(data)); var stream = new Mp4Demuxer(stream(data, sized))) {
                var expected = Packets.readAll(file);
                if (stream.durationMicros() < 0) {
                    assertEquals(Track.UNKNOWN_DURATION, stream.tracks().getFirst().duration());
                }
                var actual = Packets.readAll(stream);
                assertEquals(expected.stream().map(Packet::pts).toList(), actual.stream().map(Packet::pts).toList());
                assertEquals(expected.stream().map(Packet::flags).toList(),
                        actual.stream().map(Packet::flags).toList());
                assertEquals(file.durationMicros(), stream.durationMicros());
            }
        }

        @Test
        @DisplayName("are part of a movie whose edit covers the samples of the moov only")
        void recording() throws Exception {
            var output = MediaSink.memory();
            try (var source = MediaSource.of(Conformance.vector("fate-mov-frag-recording-negative-cts.mov"))) {
                Transcoder.transcode(source, output, TranscodeOptions.remux(OutputContainer.MP4));
            }
            var probed = probed(output.toByteArray(), "v:0");
            assertEquals(20, probed[2]);
            assertEquals(840, probed[1]);
        }
    }

    @Nested
    @DisplayName("an edit in coarse ticks")
    class CoarseEdit {
        /** An edit list in the milliseconds of the movie over media in samples. */
        private static byte[] file(long milliseconds) {
            return pcmFile(elst(milliseconds, 0, 1), milliseconds, 1000);
        }

        @ParameterizedTest
        @ValueSource(longs = {374, 375, 376})
        @DisplayName("plays to the end of the media it ends less than a tick from")
        void withinTick(long milliseconds) throws Exception {
            // 3000 samples at 8 kHz are 375 ms, so an edit one tick off is a real one
            var expected = new ArrayList<Integer>();
            media(expected, 0, milliseconds == 374 ? 2992 : MEDIA);
            assertEquals(expected, read(file(milliseconds)));
        }

        @Test
        @DisplayName("keeps the samples its duration rounds away")
        void roundedAway() throws Exception {
            // at 7 ticks per second 3000 samples are 2.625 ticks
            var expected = new ArrayList<Integer>();
            media(expected, 0, MEDIA);
            assertEquals(expected, read(pcmFile(elst(2, 0, 1), 2, 7)));
            assertEquals(expected, read(pcmFile(elst(3, 0, 1), 3, 7)));
            assertEquals(8000 / 7 + 1, read(pcmFile(elst(1, 0, 1), 1, 7)).size());
        }
    }

    @Nested
    @DisplayName("a pause in sound timed to the sample")
    class ExactPause {
        @ParameterizedTest(name = "of {0} samples behind {1}")
        @CsvSource({"1, 1", "1, 1500", "4, 1", "4, 1500", "12, 1", "12, 2000", "400, 1"})
        @DisplayName("is kept however short it is")
        void kept(int pause, int behind) throws Exception {
            var expected = new ArrayList<Integer>();
            media(expected, 0, behind);
            Mp4AudioEditGapTest.silence(expected, pause);
            media(expected, behind, MEDIA);
            var file = pcmFile(new byte[0], MEDIA + pause, RATE, behind - 1, 1, 1, 1 + pause, MEDIA - behind, 1);
            assertEquals(expected, read(file));
        }
    }

    @Nested
    @DisplayName("sound that begins late")
    class LateSound {
        private static byte[] lateFile() {
            return pcmFile(elst(4000, -1, 1, MEDIA, 0, 1), 4000 + MEDIA);
        }

        @ParameterizedTest(name = "{0} us")
        @CsvSource({"0, 0", "300000, 0", "500000, 0", "500125, 1", "625000, 1000", "874875, 2999", "875000, 3000",
                "2000000, 3000"})
        @DisplayName("is sought by the time of the file")
        void seek(long micros, int first) throws Exception {
            try (var reader = AudioReader.open(MediaSource.of(lateFile()))) {
                assertEquals(500_000, reader.startMicros());
                assertEquals(875_000, reader.durationMicros());
                reader.seek(micros);
                var block = reader.read();
                var count = 0;
                if (first < MEDIA) {
                    assertEquals(first + 1, Math.round(block.plane(0)[0] * 32768));
                }
                for (; block != null; block = reader.read()) {
                    count += block.frames();
                }
                assertEquals(MEDIA - first, count);
                assertEquals(500_000, reader.startMicros());
            }
        }

        @Test
        @DisplayName("tells its start before and after the first read, and loses nothing by it")
        void start() throws Exception {
            try (var reader = AudioReader.open(MediaSource.of(lateFile()))) {
                assertEquals(500_000, reader.startMicros());
                var count = 0;
                for (var block = reader.read(); block != null; block = reader.read()) {
                    count += block.frames();
                }
                assertEquals(MEDIA, count);
                assertEquals(500_000, reader.startMicros());
            }
        }

        @ParameterizedTest(name = "{0} to {1} us into {2}")
        @CsvSource({"0, -1, MATROSKA, 500000, 3000, 1", "0, -1, MOV, 500000, 3000, 1", "200000, 700000, MATROSKA, 300000, 1600, 1",
                "600000, 800000, MATROSKA, 0, 1600, 801", "0, -1, WAV, 0, 3000, 1"})
        @DisplayName("keeps its distance when it is coded again")
        void coded(long start, long end, OutputContainer container, long begins, int frames, int first) throws Exception {
            for (var seeking : new boolean[]{true, false}) {
                var options = TranscodeOptions.of(container).toBuilder().seeking(seeking)
                        .audio(AudioTranscodeOptions.builder().codec(Codec.PCM_S16LE).gainDb(1e-9).build());
                if (end > 0) {
                    options.range(start, end);
                }
                var output = MediaSink.memory();
                Transcoder.transcode(MediaSource.of(lateFile()), output, options.build());
                try (var reader = AudioReader.open(MediaSource.of(output.toByteArray()))) {
                    assertEquals(begins, reader.startMicros());
                }
                var samples = read(output.toByteArray());
                assertEquals(frames, samples.size());
                assertEquals(first, samples.getFirst());
            }
        }

        @ParameterizedTest(name = "{0} to {1} us, coded {2}")
        @CsvSource({"0, 400000, false", "0, 400000, true", "900000, 1000000, false", "900000, 1000000, true"})
        @DisplayName("gives no empty file for a range it does not play in")
        void emptyRange(long start, long end, boolean coded) {
            var options = TranscodeOptions.remux(OutputContainer.MATROSKA).toBuilder().range(start, end)
                    .audio(coded ? AudioTranscodeOptions.encode(Codec.PCM_F32LE) : AudioTranscodeOptions.copy()).build();
            assertThrows(IllegalArgumentException.class, () -> Transcoder.transcode(MediaSource.of(lateFile()),
                    MediaSink.memory(), options));
        }

        @Test
        @DisplayName("keeps its distance in every file of a concatenation")
        void joined() throws Exception {
            var options = TranscodeOptions.of(OutputContainer.MATROSKA).toBuilder()
                    .audio(AudioTranscodeOptions.builder().codec(Codec.PCM_S16LE).gainDb(1e-9).build()).build();
            var tone = tone();
            var video = VideoTrack.builder().id(1).codec(Codec.MJPEG).timeBase(new Rational(1, 25)).width(16).height(16)
                    .build();
            var sound = tone.track().toBuilder().id(2).build();
            var packets = new ArrayList<Packet>();
            for (var index = 0; index < 75; index++) {
                packets.add(new Packet(1, new byte[]{(byte) 0xFF, (byte) 0xD8, 1}, index, index, 1, true));
            }
            TrackTimesTest.late(tone.packets(), RATE / 2).forEach(packet -> packets.add(packet.withTrackId(2)));
            packets.sort(java.util.Comparator.comparingDouble(packet -> packet.trackId() == 1 ? packet.dts() / 25.0
                    : packet.dts() / (double) RATE));
            var file = MuxSupport.toMemory(List.of(video, sound), packets, MatroskaMuxer::new);
            var output = MediaSink.memory();
            Transcoder.concat(List.of(MediaSource.of(file), MediaSource.of(file)), output, options);
            try (var reader = AudioReader.open(MediaSource.of(output.toByteArray()))) {
                assertEquals(500_000, reader.startMicros());
                // 2 s of sound, 1 s without (0.5 s left of the first file, 0.5 s before the sound of the second), 2 s
                var count = 0;
                for (var block = reader.read(); block != null; block = reader.read()) {
                    count += block.frames();
                }
                assertEquals(5 * RATE, count);
            }
        }
    }

    @org.junit.jupiter.params.ParameterizedTest(name = "every packet: {0}")
    @org.junit.jupiter.params.provider.ValueSource(booleans = {true, false})
    @DisplayName("a composition offset of sound is its time when every packet has it, and a mistake when the first has it alone")
    void soundOffset(boolean every) throws Exception {
        var input = com.github.auties00.smalt.testkit.Fixtures.read(com.github.auties00.smalt.testkit.Fixtures.tone("mka",
                440, 48_000, 2, 1, java.util.List.of("-c:a", "ac3")));
        var source = com.github.auties00.smalt.container.MuxSupport.demux(input);
        var offset = every ? 48_000 : 700;
        var packets = new java.util.ArrayList<com.github.auties00.smalt.track.Packet>();
        for (var packet : source.order()) {
            packets.add(every || packets.isEmpty() ? packet.withTiming(packet.pts() + offset, packet.dts(), packet.duration())
                    : packet);
        }
        var file = com.github.auties00.smalt.container.MuxSupport.toMemory(source.tracks(), packets, Mp4Muxer::new);
        var start = every ? 1_000_000 : 0;
        assertEquals(start, com.github.auties00.smalt.container.Containers.startMicros(
                com.github.auties00.smalt.io.MediaSource.of(file)), "start of the sound");
        for (var container : java.util.List.of(com.github.auties00.smalt.transcode.OutputContainer.MATROSKA,
                com.github.auties00.smalt.transcode.OutputContainer.MP4,
                com.github.auties00.smalt.transcode.OutputContainer.FRAGMENTED_MP4)) {
            var copy = com.github.auties00.smalt.io.MediaSink.memory();
            com.github.auties00.smalt.transcode.Transcoder.transcode(com.github.auties00.smalt.io.MediaSource.of(file), copy,
                    com.github.auties00.smalt.transcode.TranscodeOptions.remux(container));
            var probe = com.github.auties00.smalt.container.ContainerProbe.probe(com.github.auties00.smalt.container.MuxSupport
                    .save("offset-" + every + "." + container.extension(), copy.toByteArray()));
            var unit = probe.streams().getFirst().fields().get("time_base").split("/");
            // a copy inside MP4 keeps the offset of the first sample alone, as the file has it
            var offsetAlone = !every && container == com.github.auties00.smalt.transcode.OutputContainer.MP4
                    ? offset / 48_000.0 : 0;
            // ffprobe takes the 256 samples of the codec's delay off, 5.3 ms, where the container tells it
            assertEquals(start / 1e6 + offsetAlone, probe.packets().getFirst().pts() * Double.parseDouble(unit[0])
                    / Double.parseDouble(unit[1]), 0.0065, "start of the copy to " + container + " in ffprobe");
            assertEquals(packets.size(), probe.packets().size(), "packets of the copy to " + container + " in ffprobe");
        }
    }

    @org.junit.jupiter.params.ParameterizedTest(name = "{0}")
    @org.junit.jupiter.params.provider.EnumSource(value = com.github.auties00.smalt.transcode.OutputContainer.class,
            names = {"MP4", "MOV", "FRAGMENTED_MP4"})
    @DisplayName("a copy hides the pictures behind an edit that is as long as all samples together")
    void editAsLongAsTheSamples(com.github.auties00.smalt.transcode.OutputContainer container) throws Exception {
        // the edit of this file ends at 120120, as long as its 120 pictures, and two of them are shown from there on
        var file = com.github.auties00.smalt.testkit.Conformance.vector("fate-mov-mp4-init-nonkeyframe.mp4");
        var copy = com.github.auties00.smalt.io.MediaSink.memory();
        com.github.auties00.smalt.transcode.Transcoder.transcode(com.github.auties00.smalt.io.MediaSource.of(file), copy,
                com.github.auties00.smalt.transcode.TranscodeOptions.remux(container));
        var shown = new java.util.ArrayList<Long>();
        try (var demuxer = com.github.auties00.smalt.container.Containers.openDemuxer(
                com.github.auties00.smalt.io.MediaSource.of(copy.toByteArray()))) {
            var video = demuxer.tracks().getFirst();
            for (var packet = demuxer.read(); packet != null; packet = demuxer.read()) {
                if (packet.trackId() == video.id()
                        && !packet.flags().contains(com.github.auties00.smalt.track.PacketFlag.DISCARD)) {
                    shown.add(packet.pts());
                }
            }
        }
        assertEquals(118, shown.size(), "pictures shown");
        assertEquals(119_119, java.util.Collections.max(shown), "the last picture shown");
    }

    /** {@return a file with every sample of its sound offset and an edit that begins at a time of its media} */
    private static byte[] composed(byte[] file, int offset, int mediaTime) {
        return boxes(file, 0, file.length, offset, mediaTime);
    }

    private static byte[] boxes(byte[] file, int from, int to, int offset, int mediaTime) {
        var out = new java.io.ByteArrayOutputStream();
        var in = java.nio.ByteBuffer.wrap(file);
        for (var at = from; at < to; at += in.getInt(at)) {
            var size = in.getInt(at);
            var type = new String(file, at + 4, 4, java.nio.charset.StandardCharsets.ISO_8859_1);
            byte[] body;
            switch (type) {
                case "moov", "trak", "mdia", "minf", "stbl", "edts" ->
                        body = boxes(file, at + 8, at + size, offset, mediaTime);
                default -> {
                    body = java.util.Arrays.copyOfRange(file, at + 8, at + size);
                    if (type.equals("elst")) {
                        java.nio.ByteBuffer.wrap(body).putInt(12, mediaTime);
                    }
                }
            }
            out.writeBytes(java.nio.ByteBuffer.allocate(8).putInt(body.length + 8).put(file, at + 4, 4).array());
            out.writeBytes(body);
            if (type.equals("stts")) {
                var samples = 0;
                for (var entry = 8; entry < body.length; entry += 8) {
                    samples += java.nio.ByteBuffer.wrap(body).getInt(entry);
                }
                out.writeBytes(java.nio.ByteBuffer.allocate(24).putInt(24).putInt(0x63747473).putInt(0).putInt(1)
                        .putInt(samples).putInt(offset).array());
            }
        }
        return out.toByteArray();
    }

    @org.junit.jupiter.params.ParameterizedTest(name = "every sample {0} later, edit from {1}")
    @org.junit.jupiter.params.provider.CsvSource({"48000, 49024, 0, 1024", "48000, 48000, 0, 0", "48000, 24000, 500000, 0",
            "48000, 0, 1000000, 0", "0, 1024, 0, 1024"})
    @DisplayName("an edit begins at a time of composition, so that an offset it counts drops no sound")
    void editCountsTheOffset(int offset, int mediaTime, long start, int skip) throws Exception {
        // ffprobe stamps such sound one offset late, but decodes all of it; MP4Box places it at the edit
        var input = com.github.auties00.smalt.testkit.Fixtures.read(com.github.auties00.smalt.testkit.Fixtures.tone("m4a",
                440, 48_000, 2, 2, java.util.List.of("-c:a", "aac")));
        var file = composed(input, offset, mediaTime);
        try (var demuxer = new Mp4Demuxer(com.github.auties00.smalt.io.MediaSource.of(file))) {
            var track = (com.github.auties00.smalt.track.AudioTrack) demuxer.tracks().getFirst();
            assertEquals(skip, track.skipSamples(), "samples dropped");
            assertEquals(start, track.timeBase().toMicros(demuxer.read().pts()), "first packet");
        }
        assertEquals(start, com.github.auties00.smalt.container.Containers.startMicros(
                com.github.auties00.smalt.io.MediaSource.of(file)), "start of the sound");
    }

    @Test
    @DisplayName("Opus whose edit drops more than its pre-skip keeps its end in a copy")
    void opusSkippedFurther() throws Exception {
        // as ffmpeg writes what it copies from Matroska with its times: an edit from 336 samples, 24 behind the pre-skip
        var file = composed(com.github.auties00.smalt.testkit.Fixtures.read(com.github.auties00.smalt.testkit.Fixtures.tone(
                "mp4", 440, 48_000, 2, 2, java.util.List.of("-c:a", "libopus"))), 0, 336);
        var source = MuxSupport.demux(file);
        var last = source.order().getLast();
        var cut = Math.max(0, last.pts() + last.duration() - 336 - source.tracks().getFirst().duration());
        var copy = MediaSink.memory();
        Transcoder.transcode(MediaSource.of(file), copy, TranscodeOptions.remux(OutputContainer.MATROSKA));
        assertEquals(cut, MuxSupport.demux(copy.toByteArray()).order().getLast().sideData().discardEnd(), 48);
    }
}
