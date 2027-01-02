package com.github.auties00.smalt.container.matroska;

import com.github.auties00.smalt.audio.ChannelLayout;
import com.github.auties00.smalt.container.ContainerProbe;
import com.github.auties00.smalt.container.MuxSupport;
import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.image.ColorInfo;
import com.github.auties00.smalt.image.Orientation;
import com.github.auties00.smalt.internal.tags.EbmlIds;
import com.github.auties00.smalt.io.MediaSink;
import com.github.auties00.smalt.testkit.Fixtures;
import com.github.auties00.smalt.track.AudioTrack;
import com.github.auties00.smalt.track.Codec;
import com.github.auties00.smalt.track.Packet;
import com.github.auties00.smalt.track.Rational;
import com.github.auties00.smalt.track.Track;
import com.github.auties00.smalt.track.TrackDisposition;
import com.github.auties00.smalt.track.TrackKind;
import com.github.auties00.smalt.track.VideoTrack;
import java.io.IOException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.util.ArrayList;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.List;
import java.util.Optional;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Covers {@link MatroskaMuxer}: remuxing ffmpeg-made inputs of every supported codec through
 * Smalt's demuxers, the structure of the output (sizes, SeekHead, Cues, Duration), the three
 * output modes, ffmpeg decoding the output cleanly, and the rejection of invalid tracks.
 */
@DisplayName("MatroskaMuxer")
class MatroskaMuxerTest {
    static Stream<Arguments> inputs() {
        return Stream.of(
                Arguments.of("vp9-opus", "webm", List.of("-c:v", "libvpx-vp9", "-deadline", "realtime", "-cpu-used", "8", "-g", "15", "-c:a", "libopus"), true),
                Arguments.of("vp8-vorbis", "webm", List.of("-c:v", "libvpx", "-deadline", "realtime", "-g", "15", "-c:a", "libvorbis"), true),
                Arguments.of("av1-opus", "mp4", List.of("-c:v", "libaom-av1", "-cpu-used", "8", "-usage", "realtime", "-g", "15", "-c:a", "libopus"), true),
                Arguments.of("h264-aac", "mp4", List.of("-c:v", "libx264", "-bf", "2", "-g", "15", "-c:a", "aac"), false),
                Arguments.of("hevc-flac", "mkv", List.of("-c:v", "libx265", "-x265-params", "log-level=none:keyint=15", "-c:a", "flac"), false),
                Arguments.of("h264-mp3", "mkv", List.of("-c:v", "libx264", "-g", "15", "-c:a", "libmp3lame"), false),
                Arguments.of("h264-pcm", "mkv", List.of("-c:v", "libx264", "-g", "15", "-c:a", "pcm_s24le"), false));
    }

    private static MatroskaMuxerOptions optionsFor(boolean webm) {
        return webm ? MatroskaMuxerOptions.webm() : MatroskaMuxerOptions.matroska();
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("inputs")
    @DisplayName("remuxes every packet, keeps timing within a tick and decodes cleanly with ffmpeg")
    void remux(String name, String extension, List<String> codecs, boolean webm) throws Exception {
        var input = Fixtures.read(Fixtures.testVideo(extension, 160, 120, 1.5, codecs));
        var source = MuxSupport.demux(input);
        var output = MuxSupport.toMemory(source.tracks(), source.order(), sink -> new MatroskaMuxer(sink, optionsFor(webm)));
        var structure = MatroskaStructure.check(output);
        assertEquals(webm ? "webm" : "matroska", structure.docType);
        assertTrue(structure.seeks.containsKey((long) EbmlIds.CUES), "SeekHead lists Cues");
        assertFalse(structure.cues.isEmpty());
        assertTrue(structure.duration > 1000);
        var result = MuxSupport.demux(output);
        var map = new HashMap<Integer, Integer>();
        for (var index = 0; index < source.tracks().size(); index++) {
            map.put(source.tracks().get(index).id(), result.tracks().get(index).id());
            assertEquals(source.tracks().get(index).codec(), result.tracks().get(index).codec());
        }
        MuxSupport.assertSamePayloads(source, result, map);
        for (var index = 0; index < source.tracks().size(); index++) {
            var before = source.tracks().get(index);
            var after = result.tracks().get(index);
            if (before.codec() != Codec.OPUS) {
                MuxSupport.assertTimesClose(MuxSupport.ptsMicros(source, before), MuxSupport.ptsMicros(result, after), 1000);
            }
        }
        MuxSupport.assertFfmpegClean(name + ".mkv", output);
    }

    @Test
    @DisplayName("writes the same blocks to a stream, with an unknown segment size and no Cues")
    void streaming() throws Exception {
        var input = Fixtures.read(Fixtures.testVideo("webm", 160, 120, 1, List.of("-c:v", "libvpx-vp9", "-deadline", "realtime",
                "-cpu-used", "8", "-c:a", "libopus")));
        var source = MuxSupport.demux(input);
        var output = MuxSupport.toStream(source.tracks(), source.order(), sink -> new MatroskaMuxer(sink, MatroskaMuxerOptions.webm()));
        var structure = MatroskaStructure.check(output);
        assertEquals(MatroskaStructure.UNKNOWN, structure.segmentSize);
        assertTrue(structure.cues.isEmpty());
        assertFalse(structure.unknownClusters);
        assertEquals(-1, structure.duration);
        var result = MuxSupport.demux(output);
        MuxSupport.assertSamePayloads(source, result, identity(source, result));
        MuxSupport.assertFfmpegClean("stream.webm", output);
    }

    @Test
    @DisplayName("writes live WebM with unknown-size clusters, block by block, on any sink")
    void live() throws Exception {
        var input = Fixtures.read(Fixtures.testVideo("webm", 160, 120, 1, List.of("-c:v", "libvpx-vp9", "-deadline", "realtime",
                "-cpu-used", "8", "-c:a", "libopus")));
        var source = MuxSupport.demux(input);
        var viaMemory = MuxSupport.toMemory(source.tracks(), source.order(), sink -> new MatroskaMuxer(sink, MatroskaMuxerOptions.liveWebm()));
        var viaStream = MuxSupport.toStream(source.tracks(), source.order(), sink -> new MatroskaMuxer(sink, MatroskaMuxerOptions.liveWebm()));
        assertArrayEquals(viaMemory, viaStream);
        var structure = MatroskaStructure.check(viaStream);
        assertTrue(structure.unknownClusters);
        assertEquals(MatroskaStructure.UNKNOWN, structure.segmentSize);
        var result = MuxSupport.demux(viaStream);
        MuxSupport.assertSamePayloads(source, result, identity(source, result));
        MuxSupport.assertFfmpegClean("live.webm", viaStream);
    }

    @Test
    @DisplayName("remuxes Ogg Opus to WebM with the pre-skip as CodecDelay and the end trim as DiscardPadding")
    void oggOpus() throws Exception {
        var input = Fixtures.read(Fixtures.tone("ogg", 440, 48_000, 2, 1.01, List.of("-c:a", "libopus")));
        var source = MuxSupport.demux(input);
        var output = MuxSupport.toMemory(source.tracks(), source.order(), sink -> new MatroskaMuxer(sink, MatroskaMuxerOptions.webm()));
        MatroskaStructure.check(output);
        var result = MuxSupport.demux(output);
        MuxSupport.assertSamePayloads(source, result, identity(source, result));
        var sourceTrack = source.tracks().getFirst();
        var resultTrack = result.tracks().getFirst();
        var before = source.packetsOf(sourceTrack);
        var after = result.packetsOf(resultTrack);
        assertEquals(before.getLast().duration(), after.getLast().duration(), "trimmed duration of the last packet");
        var path = MuxSupport.save("ogg-opus.webm", output);
        var probeIn = ContainerProbe.probe(MuxSupport.save("ogg-opus.ogg", input));
        var probeOut = ContainerProbe.probe(path);
        var startIn = probeIn.packets().getFirst().pts() * 1_000_000 / 48_000;
        var startOut = probeOut.packets().getFirst().pts() * 1000;
        assertTrue(Math.abs(startIn - startOut) <= 1000, "ffmpeg sees the same start after subtracting CodecDelay: "
                + startIn + " vs " + startOut);
        MuxSupport.assertFfmpegClean("ogg-opus.webm", output);
        var decodedIn = com.github.auties00.smalt.testkit.Oracle.decodeAudio(MuxSupport.save("ogg-opus-in.ogg", input));
        var decodedOut = com.github.auties00.smalt.testkit.Oracle.decodeAudio(path);
        assertEquals(decodedIn.length, decodedOut.length, "ffmpeg decodes the same number of samples");
    }

    @Test
    @DisplayName("a copy of a copy of Opus starts when the file of ffmpeg does, whatever container it came from")
    void opusStart() throws Exception {
        var file = Fixtures.read(Fixtures.tone("webm", 440, 48_000, 2, 1.01, List.of("-c:a", "libopus")));
        var start = ContainerProbe.probe(MuxSupport.save("opus-start.webm", file)).packets().getFirst().pts();
        for (var copy = 1; copy <= 3; copy++) {
            var source = MuxSupport.demux(file);
            file = MuxSupport.toMemory(source.tracks(), source.order(),
                    sink -> new MatroskaMuxer(sink, MatroskaMuxerOptions.webm()));
            var probe = ContainerProbe.probe(MuxSupport.save("opus-start-" + copy + ".webm", file));
            assertEquals(start, probe.packets().getFirst().pts(), "start of copy " + copy + " in ffprobe");
        }
    }

    /** {@return where the value of the only segment Duration of a file lies} */
    private static int durationOffset(byte[] file, double value) {
        var wanted = new byte[11];
        java.nio.ByteBuffer.wrap(wanted).putShort((short) 0x4489).put((byte) 0x88).putDouble(value);
        for (var offset = 0; offset + wanted.length <= file.length; offset++) {
            if (java.util.Arrays.equals(file, offset, offset + wanted.length, wanted, 0, wanted.length)) {
                return offset + 3;
            }
        }
        throw new AssertionError("no segment Duration of " + value);
    }

    @ParameterizedTest(name = "video {0} s late, sound {1} s late")
    @org.junit.jupiter.params.provider.CsvSource({"0, 5", "5, 0", "5, 5", "5, 2"})
    @DisplayName("a length stated without the start cuts neither pictures nor sound that begin late")
    void statedLengthOfBoth(int videoDelay, int audioDelay) throws Exception {
        var input = Fixtures.read(Fixtures.ffmpeg("mkv", List.of("-f", "lavfi", "-i", "testsrc2=size=64x48:rate=25",
                "-f", "lavfi", "-i", "sine=frequency=440:sample_rate=48000"), List.of("-t", "4", "-c:v", "libx264", "-bf",
                "2", "-g", "25", "-c:a", "aac")));
        var source = MuxSupport.demux(input);
        var file = MuxSupport.toMemory(source.tracks(), source.order(), MatroskaMuxer::new);
        var late = new ArrayList<Packet>();
        for (var packet : source.order()) {
            var track = source.tracks().stream().filter(each -> each.id() == packet.trackId()).findFirst().orElseThrow();
            var delay = Rational.MICROSECONDS.rescale(1_000_000L * (track instanceof VideoTrack ? videoDelay : audioDelay),
                    track.timeBase());
            late.add(packet.withTiming(packet.pts() == Packet.NO_TIMESTAMP ? packet.pts() : packet.pts() + delay,
                    packet.dts() == Packet.NO_TIMESTAMP ? packet.dts() : packet.dts() + delay, packet.duration()));
        }
        var shifted = MuxSupport.toMemory(source.tracks(), late, MatroskaMuxer::new);
        java.nio.ByteBuffer.wrap(shifted).putDouble(durationOffset(shifted, MatroskaStructure.check(shifted).duration),
                MatroskaStructure.check(file).duration);
        for (var container : List.of(com.github.auties00.smalt.transcode.OutputContainer.MP4,
                com.github.auties00.smalt.transcode.OutputContainer.MOV,
                com.github.auties00.smalt.transcode.OutputContainer.FRAGMENTED_MP4,
                com.github.auties00.smalt.transcode.OutputContainer.MATROSKA)) {
            var copy = MediaSink.memory();
            com.github.auties00.smalt.transcode.Transcoder.transcode(com.github.auties00.smalt.io.MediaSource.of(shifted),
                    copy, com.github.auties00.smalt.transcode.TranscodeOptions.remux(container));
            var probe = ContainerProbe.probe(MuxSupport.save("late-" + videoDelay + "-" + audioDelay + "-" + container + "."
                    + container.extension(), copy.toByteArray()));
            for (var stream : probe.streams()) {
                var video = stream.fields().get("codec_type").equals("video");
                var unit = stream.fields().get("time_base").split("/");
                var packets = probe.packets().stream().filter(packet -> packet.stream() == stream.index()).toList();
                var expected = source.order().stream().filter(packet -> source.tracks().stream()
                        .anyMatch(track -> track.id() == packet.trackId() && track instanceof VideoTrack == video)).count();
                assertEquals(expected, packets.size(), container + ": packets of " + stream.fields().get("codec_type"));
                var first = packets.stream().mapToLong(ContainerProbe.ProbePacket::pts).min().orElseThrow();
                assertEquals(video ? videoDelay : audioDelay, first * Double.parseDouble(unit[0])
                        / Double.parseDouble(unit[1]), 0.03, container + ": start of " + stream.fields().get("codec_type"));
            }
        }
    }

    @ParameterizedTest(name = "{1}, {0} ms late")
    @org.junit.jupiter.params.provider.CsvSource({"0, 2", "300, 2", "1500, 2", "2000, 2", "5000, 2", "300, 4", "2000, 4",
            "5000, 4", "2000, 0"})
    @DisplayName("pictures that begin later than the sound are shown at their times in a fragmented copy")
    void latePicturesFragmented(int millis, int reordered) throws Exception {
        var input = Fixtures.read(Fixtures.ffmpeg("mkv", List.of("-f", "lavfi", "-i", "testsrc2=size=64x48:rate=25",
                "-f", "lavfi", "-i", "sine=frequency=440:sample_rate=48000"), List.of("-t", "6", "-c:v", "libx264", "-bf",
                String.valueOf(reordered), "-b_strategy", "0", "-g", "50", "-c:a", "aac")));
        var source = MuxSupport.demux(input);
        var late = new ArrayList<Packet>();
        var expected = new ArrayList<Long>();
        for (var packet : source.order()) {
            var track = source.tracks().stream().filter(each -> each.id() == packet.trackId()).findFirst().orElseThrow();
            if (!(track instanceof VideoTrack)) {
                late.add(packet);
                continue;
            }
            var delay = Rational.MICROSECONDS.rescale(1_000L * millis, track.timeBase());
            late.add(packet.withTiming(packet.pts() + delay, packet.dts() == Packet.NO_TIMESTAMP ? packet.dts()
                    : packet.dts() + delay, packet.duration()));
            expected.add(track.timeBase().toMicros(packet.pts() + delay));
        }
        expected.sort(null);
        var copy = MediaSink.memory();
        com.github.auties00.smalt.transcode.Transcoder.transcode(com.github.auties00.smalt.io.MediaSource.of(
                MuxSupport.toMemory(source.tracks(), late, MatroskaMuxer::new)), copy, com.github.auties00.smalt.transcode
                .TranscodeOptions.remux(com.github.auties00.smalt.transcode.OutputContainer.FRAGMENTED_MP4));
        var probe = ContainerProbe.probe(MuxSupport.save("fragmented-late-" + millis + "-" + reordered + ".mp4",
                copy.toByteArray()));
        for (var stream : probe.streams()) {
            if (stream.fields().get("codec_type").equals("video")) {
                var unit = stream.fields().get("time_base").split("/");
                var shown = probe.packets().stream().filter(packet -> packet.stream() == stream.index()).map(packet ->
                        Math.round(packet.pts() * 1e6 * Integer.parseInt(unit[0]) / Integer.parseInt(unit[1]))).sorted().toList();
                MuxSupport.assertTimesClose(expected, shown, 1_500);
            }
        }
    }

    @Test
    @DisplayName("a live file cuts no packet in the middle by a length stated too short, and the last one by its own")
    void liveRoundedLengths() throws Exception {
        var source = MuxSupport.demux(Fixtures.read(Fixtures.tone("mka", 440, 48_000, 2, 1, List.of("-c:a", "aac"))));
        var track = source.tracks().getFirst();
        var shorter = Rational.MILLISECONDS.rescale(3, track.timeBase());
        var packets = new ArrayList<Packet>();
        for (var packet : source.order()) {
            var whole = Rational.timeBaseOf(48_000).rescale(1024, track.timeBase());
            packets.add(packet.withTiming(packet.pts(), packet.dts(), whole - shorter));
        }
        var file = MuxSupport.toMemory(source.tracks(), packets, sink -> new MatroskaMuxer(sink,
                MatroskaMuxerOptions.builder().live(true).build()));
        var read = MuxSupport.demux(file).order();
        assertEquals(packets.size(), read.size());
        for (var index = 0; index < read.size(); index++) {
            assertEquals(index == read.size() - 1, read.get(index).sideData().discardEnd() > 0, "packet " + index);
        }
    }

    static Stream<Arguments> soundCodecs() {
        return Stream.of(Arguments.of("m4a", "aac"), Arguments.of("mp3", "libmp3lame"), Arguments.of("mka", "ac3"),
                Arguments.of("mka", "eac3"), Arguments.of("ogg", "libopus"), Arguments.of("ogg", "libvorbis"),
                Arguments.of("flac", "flac"), Arguments.of("wav", "pcm_s16le"));
    }

    @ParameterizedTest(name = "{1}")
    @MethodSource("soundCodecs")
    @DisplayName("a length the file states without the start of the sound cuts nothing of it")
    void statedLengthCutsNothing(String container, String codec) throws Exception {
        var input = Fixtures.read(Fixtures.tone(container, 440, 48_000, 2, 1.5, List.of("-c:a", codec)));
        var source = MuxSupport.demux(input);
        var file = MuxSupport.toMemory(source.tracks(), source.order(), MatroskaMuxer::new);
        var late = new ArrayList<Packet>();
        var parsed = MuxSupport.demux(file);
        for (var packet : parsed.order()) {
            var second = Rational.MICROSECONDS.rescale(1_000_000, parsed.tracks().getFirst().timeBase());
            late.add(packet.withTiming(packet.pts() + second, packet.dts() + second, packet.duration()));
        }
        // as mkvmerge writes sound that starts late: the segment states the length, and its times start a second later
        var shifted = MuxSupport.toMemory(parsed.tracks(), late, MatroskaMuxer::new);
        var length = MatroskaStructure.check(file).duration;
        var at = durationOffset(shifted, MatroskaStructure.check(shifted).duration);
        java.nio.ByteBuffer.wrap(shifted).putDouble(at, length);
        try (var whole = com.github.auties00.smalt.container.Containers.openDemuxer(
                com.github.auties00.smalt.io.MediaSource.of(shifted))) {
            var track = whole.tracks().getFirst();
            assertTrue(track.durationStated(), "a stated duration");
            var packets = 0;
            while (whole.read() != null) {
                packets++;
            }
            assertEquals(late.size(), packets, "packets");
            assertEquals(length / 1000 + 1, whole.durationMicros() / 1e6, 0.05, "the packets tell the end once read");
        }
        var copy = MediaSink.memory();
        com.github.auties00.smalt.transcode.Transcoder.transcode(com.github.auties00.smalt.io.MediaSource.of(shifted), copy,
                com.github.auties00.smalt.transcode.TranscodeOptions.remux(codec.equals("libvorbis")
                        ? com.github.auties00.smalt.transcode.OutputContainer.MATROSKA
                        : com.github.auties00.smalt.transcode.OutputContainer.MP4));
        var probe = ContainerProbe.probe(MuxSupport.save("stated-" + codec + ".bin", copy.toByteArray()));
        var unit = probe.streams().getFirst().fields().get("time_base").split("/");
        var seconds = Double.parseDouble(unit[0]) / Double.parseDouble(unit[1]);
        assertEquals(1.0, probe.packets().getFirst().pts() * seconds, 0.06, "start of the copy in ffprobe");
        assertEquals(length / 1000 + 1, probe.packets().getLast().pts() * seconds, 0.16, "last packet of the copy in ffprobe");
    }

    @ParameterizedTest(name = "{0} samples")
    @org.junit.jupiter.params.provider.ValueSource(ints = {1, 1000, 69_999, 70_000, 70_001})
    @DisplayName("ends the segment Duration on the last sample, finer than a millisecond, so no sample is cut")
    void exactDuration(int samples) throws IOException, MediaException, InterruptedException {
        var track = AudioTrack.builder().id(1).codec(Codec.PCM_S16LE).timeBase(new Rational(1, 44_100))
                .sampleRate(44_100).layout(ChannelLayout.MONO).build();
        var sink = MediaSink.memory();
        try (var muxer = new MatroskaMuxer(sink)) {
            muxer.addTrack(track);
            for (var start = 0; start < samples; start += 1000) {
                var count = Math.min(1000, samples - start);
                muxer.writePacket(new Packet(1, new byte[2 * count], start, start, count, true));
            }
            muxer.finish();
        }
        var structure = MatroskaStructure.check(sink.toByteArray());
        assertEquals(samples * 1000.0 / 44_100, structure.duration, 1e-6, "segment Duration in milliseconds");
        try (var demuxer = com.github.auties00.smalt.container.Containers.openDemuxer(
                com.github.auties00.smalt.io.MediaSource.of(sink.toByteArray()))) {
            assertEquals(samples, demuxer.tracks().getFirst().duration(), "track duration in samples");
        }
    }

    @Test
    @DisplayName("produces byte-identical output for the same input")
    void deterministic() throws Exception {
        var input = Fixtures.read(Fixtures.testVideo("mp4", 160, 120, 1, List.of("-c:v", "libx264", "-c:a", "aac")));
        var source = MuxSupport.demux(input);
        var first = MuxSupport.toMemory(source.tracks(), source.order(), MatroskaMuxer::new);
        var second = MuxSupport.toMemory(source.tracks(), source.order(), MatroskaMuxer::new);
        assertArrayEquals(first, second);
    }

    @Nested
    @DisplayName("track description")
    class Description {
        @Test
        @DisplayName("writes language, flags, color and frame rate")
        void metadata() throws IOException, MediaException, InterruptedException {
            var input = Fixtures.read(Fixtures.testVideo("webm", 160, 120, 1, List.of("-c:v", "libvpx-vp9", "-deadline", "realtime",
                    "-cpu-used", "8", "-c:a", "libopus")));
            var source = MuxSupport.demux(input);
            var video = (VideoTrack) source.tracks().stream().filter(track -> track.kind() == TrackKind.VIDEO).findFirst().orElseThrow();
            var audio = (AudioTrack) source.tracks().stream().filter(track -> track.kind() == TrackKind.AUDIO).findFirst().orElseThrow();
            var colored = VideoTrack.builder()
                    .id(video.id())
                    .codec(video.codec())
                    .timeBase(video.timeBase())
                    .duration(video.duration())
                    .codecConfig(video.codecConfig().orElse(null))
                    .language("ita")
                    .width(video.width())
                    .height(video.height())
                    .orientation(Orientation.NORMAL)
                    .frameRate(new Rational(30, 1))
                    .color(ColorInfo.BT709_LIMITED)
                    .build();
            var sink = MediaSink.memory();
            try (var muxer = new MatroskaMuxer(sink, MatroskaMuxerOptions.webm().toBuilder().title("title").build())) {
                muxer.addTrack(colored, EnumSet.of(TrackDisposition.DEFAULT));
                muxer.addTrack(audio, EnumSet.of(TrackDisposition.FORCED, TrackDisposition.COMMENTARY));
                for (var element : source.order()) {
                    muxer.writePacket(element);
                }
                muxer.finish();
            }
            var result = MuxSupport.demux(sink.toByteArray());
            var readVideo = (VideoTrack) result.tracks().getFirst();
            assertEquals(Optional.of("ita"), readVideo.language());
            assertEquals(Optional.of(ColorInfo.BT709_LIMITED), readVideo.color());
            // DefaultDuration stores whole nanoseconds, so 30 fps reads back as 1e9 / 33333333
            assertEquals(30.0, readVideo.frameRate().orElseThrow().toDouble(), 1e-6);
            var probe = ContainerProbe.probe(MuxSupport.save("metadata.webm", sink.toByteArray()));
            // the VP9 bitstream's own color space (unknown) overrides the container's matrix in ffprobe
            assertEquals("bt709", probe.streams().getFirst().get("color_primaries"));
            assertEquals("bt709", probe.streams().getFirst().get("color_transfer"));
            assertEquals("tv", probe.streams().getFirst().get("color_range"));
            assertEquals("1", probe.streams().get(1).get("disposition:forced"));
            assertEquals("1", probe.streams().get(1).get("disposition:comment"));
            assertEquals("0", probe.streams().get(1).get("disposition:default"));
        }

        @Test
        @DisplayName("synthesizes the AV1 CodecPrivate from the sequence header of a track without a configuration")
        void av1WithoutConfiguration() throws Exception {
            var input = Fixtures.read(Fixtures.ffmpeg("webm", List.of("-f", "lavfi", "-i", "testsrc2=size=96x64:rate=10:duration=1"),
                    List.of("-c:v", "libaom-av1", "-cpu-used", "8", "-usage", "realtime")));
            var source = MuxSupport.demux(input);
            // the track as a stream without a container gives it: no configuration record
            var bare = ((com.github.auties00.smalt.track.VideoTrack) source.tracks().getFirst()).toBuilder()
                    .codecConfig(null).build();
            var output = MuxSupport.toMemory(List.of(bare), source.order(), sink -> new MatroskaMuxer(sink, MatroskaMuxerOptions.webm()));
            var result = MuxSupport.demux(output);
            var config = result.tracks().getFirst().codecConfig().orElseThrow();
            assertEquals((byte) 0x81, config[0]);
            var probe = ContainerProbe.probe(MuxSupport.save("bare-av1.webm", output));
            assertEquals("av1", probe.streams().getFirst().codecName());
            assertArrayEquals(config, probe.streams().getFirst().extradata());
            MuxSupport.assertFfmpegClean("bare-av1.webm", output);
        }
    }

    @Nested
    @DisplayName("edge cases")
    class Edges {
        @Test
        @DisplayName("writes a valid file for a track without packets")
        void emptyTrack() throws Exception {
            var track = pcmTrack(1);
            var output = MuxSupport.toMemory(List.of(track), List.of(), MatroskaMuxer::new);
            var structure = MatroskaStructure.check(output);
            assertTrue(structure.clusterPositions.isEmpty());
            // RFC 9559 requires a positive Duration, so the reserved element turns into Void padding of its size
            assertEquals(-1, structure.duration, "no Duration element");
            // the SeekHead, ahead of Info, names Info and Tracks by their ids too, so the elements are found by it
            var info = (int) (structure.segmentStart + structure.seeks.get((long) EbmlIds.INFO));
            var tracks = (int) (structure.segmentStart + structure.seeks.get((long) EbmlIds.TRACKS));
            var padding = indexOf(output, info, new byte[]{(byte) 0xEC, 0x40, 0x08});
            assertTrue(info < tracks && padding > info && padding < tracks, "an 11-byte Void element in Info");
            var result = MuxSupport.demux(output);
            assertEquals(1, result.tracks().size());
            assertTrue(result.order().isEmpty());
        }

        @Test
        @DisplayName("writes many tracks and interleaves them by time")
        void manyTracks() throws Exception {
            var tracks = new ArrayList<Track>();
            var packets = new ArrayList<Packet>();
            for (var id = 0; id < 24; id++) {
                tracks.add(pcmTrack(id));
            }
            for (var block = 0; block < 50; block++) {
                for (var id = 0; id < 24; id++) {
                    packets.add(new Packet(id, new byte[960 * 2], block * 960L, block * 960L, 960, true));
                }
            }
            var output = MuxSupport.toMemory(tracks, packets, MatroskaMuxer::new);
            MatroskaStructure.check(output);
            var result = MuxSupport.demux(output);
            assertEquals(24, result.tracks().size());
            assertEquals(packets.size(), result.order().size());
            MuxSupport.assertFfmpegClean("many.mkv", output);
        }

        @Test
        @DisplayName("writes blocks in decoding order when a video encoder holds frames back behind the audio")
        void delayedVideo() throws Exception {
            // 10 s of 30 fps video released the way a 35-frame lookahead coding 16-frame groups releases
            // it (each group 1.2 to 1.7 s after its first frame), interleaved with 20 ms audio packets
            var video = VideoTrack.builder().id(1).codec(Codec.VP8).timeBase(new Rational(1, 90_000))
                    .width(160).height(120).build();
            var audio = pcmTrack(2);
            record Release(double seconds, Packet packet) {
            }
            var releases = new ArrayList<Release>();
            for (var frame = 0; frame < 300; frame++) {
                var release = Math.min(300, (frame / 16 + 1) * 16 + 35) / 30.0;
                releases.add(new Release(release, new Packet(1, new byte[200], frame * 3000L, frame * 3000L, 3000, true)));
            }
            for (var block = 0; block < 500; block++) {
                releases.add(new Release(block * 0.02, new Packet(2, new byte[1920], block * 960L, block * 960L, 960, true)));
            }
            releases.sort(java.util.Comparator.comparingDouble(Release::seconds));
            var output = MuxSupport.toMemory(List.of(video, audio), releases.stream().map(Release::packet).toList(),
                    MatroskaMuxer::new);
            MatroskaStructure.check(output);
            var result = MuxSupport.demux(output);
            assertEquals(800, result.order().size());
            var timeBases = new HashMap<Integer, Rational>();
            result.tracks().forEach(track -> timeBases.put(track.id(), track.timeBase()));
            var last = Long.MIN_VALUE;
            for (var packet : result.order()) {
                var micros = timeBases.get(packet.trackId()).toMicros(packet.dts());
                assertTrue(micros >= last, "block at " + micros + " us after one at " + last + " us");
                last = micros;
            }
        }

        @Test
        @DisplayName("splits clusters when timestamps jump beyond the 16-bit block offset")
        void timestampJumps() throws Exception {
            var track = pcmTrack(0);
            var packets = new ArrayList<Packet>();
            for (var index = 0; index < 20; index++) {
                var time = index * 48_000L * 3600;
                packets.add(new Packet(0, new byte[960 * 2], time, time, 960, true));
            }
            var output = MuxSupport.toMemory(List.of(track), packets, MatroskaMuxer::new);
            var structure = MatroskaStructure.check(output);
            assertEquals(20, structure.clusterPositions.size());
            var result = MuxSupport.demux(output);
            assertEquals(19L * 3600 * 48_000, result.order().getLast().pts());
        }

        @Test
        @DisplayName("shifts negative start times to zero")
        void negativeStart() throws Exception {
            var track = pcmTrack(0);
            var packets = List.of(new Packet(0, new byte[1920], -960, -960, 960, true), new Packet(0, new byte[1920], 0, 0, 960, true));
            var result = MuxSupport.demux(MuxSupport.toMemory(List.of(track), packets, MatroskaMuxer::new));
            assertEquals(0, result.order().getFirst().pts());
            assertEquals(960, result.order().getLast().pts());
        }

        @Test
        @DisplayName("rejects timestamps that do not fit microseconds")
        void hugeTimestamps() throws MediaException.Malformed, MediaException.Unsupported {
            var track = AudioTrack.builder()
                    .id(0)
                    .codec(Codec.PCM_S16LE)
                    .timeBase(new Rational(1, 1))
                    .duration(-1)
                    .sampleRate(48_000)
                    .layout(ChannelLayout.MONO)
                    .bitsPerSample(16)
                    .skipSamples(0)
                    .build();
            try (var muxer = new MatroskaMuxer(MediaSink.memory())) {
                muxer.addTrack(track);
                assertThrows(IllegalArgumentException.class,
                        () -> muxer.writePacket(new Packet(0, new byte[2], Long.MAX_VALUE / 2, Long.MAX_VALUE / 2, 0, true)));
            }
        }

        @Test
        @DisplayName("rejects H.264 in WebM, undeclared tracks and tracks added late")
        void rejections() throws IOException, MediaException.Malformed, MediaException.Unsupported,
                MediaException.LimitExceeded, MediaException.CapacityExceeded, InterruptedException {
            var h264 = VideoTrack.builder()
                    .id(0)
                    .codec(Codec.H264)
                    .timeBase(Rational.MILLISECONDS)
                    .duration(-1)
                    .codecConfig(new byte[]{1, 2, 3})
                    .width(16)
                    .height(16)
                    .orientation(Orientation.NORMAL)
                    .build();
            try (var muxer = new MatroskaMuxer(MediaSink.memory(), MatroskaMuxerOptions.webm())) {
                assertThrows(IllegalArgumentException.class, () -> muxer.addTrack(h264));
            }
            assertFalse(MatroskaMuxer.supports(MatroskaDocType.WEBM, Codec.AAC));
            assertTrue(MatroskaMuxer.supports(MatroskaDocType.MATROSKA, Codec.AAC));
            try (var muxer = new MatroskaMuxer(MediaSink.memory())) {
                muxer.addTrack(pcmTrack(0));
                assertThrows(IllegalArgumentException.class, () -> muxer.addTrack(pcmTrack(0)));
                assertThrows(IllegalArgumentException.class, () -> muxer.writePacket(new Packet(5, new byte[2], 0, 0, 1, true)));
                muxer.writePacket(new Packet(0, new byte[2], 0, 0, 1, true));
                muxer.finish();
                assertThrows(IllegalStateException.class, () -> muxer.addTrack(pcmTrack(1)));
                assertThrows(IllegalStateException.class, muxer::finish);
            }
            // a stream cannot take a track after the first packet (MatroskaLateTracksTest covers a seekable sink)
            try (var sink = MediaSink.of(new java.io.ByteArrayOutputStream()); var muxer = new MatroskaMuxer(sink)) {
                muxer.addTrack(pcmTrack(0));
                muxer.writePacket(new Packet(0, new byte[2], 0, 0, 1, true));
                assertThrows(IllegalStateException.class, () -> muxer.addTrack(pcmTrack(1)));
            }
        }
    }

    static Stream<Arguments> aacTrims() {
        // core rate, SBR output rate (0 for none), track time base, coded frame at the output rate, last packet duration
        return Stream.of(
                Arguments.of(44_100, 0, Rational.timeBaseOf(44_100), 1024, 300),
                Arguments.of(22_050, 44_100, Rational.timeBaseOf(44_100), 2048, 700),
                // a millisecond time base rounds every packet to 23 ms, which is not a shortened frame
                Arguments.of(44_100, 0, Rational.MILLISECONDS, 1024, 0));
    }

    @ParameterizedTest(name = "{0} Hz, SBR {1}, time base {2}")
    @MethodSource("aacTrims")
    @DisplayName("declares the AAC frame as DefaultDuration and trims only a shortened last packet with DiscardPadding")
    void aacDiscardPadding(int coreRate, int outputRate, Rational timeBase, int frameSamples, int lastSamples)
            throws IOException, MediaException, InterruptedException {
        var rate = outputRate == 0 ? coreRate : outputRate;
        var track = AudioTrack.builder().id(1).codec(Codec.AAC).timeBase(timeBase)
                .codecConfig(com.github.auties00.smalt.internal.codec.AudioConfigs.audioSpecificConfig(2, coreRate, 2,
                        outputRate, false))
                .sampleRate(rate).layout(ChannelLayout.STEREO).build();
        var frameTicks = Rational.timeBaseOf(rate).rescale(frameSamples, timeBase);
        var packets = 20;
        var sink = MediaSink.memory();
        try (var muxer = new MatroskaMuxer(sink)) {
            muxer.addTrack(track);
            for (var index = 0; index < packets; index++) {
                var pts = Rational.timeBaseOf(rate).rescale((long) index * frameSamples, timeBase);
                var last = index == packets - 1 && lastSamples > 0;
                var duration = last ? Rational.timeBaseOf(rate).rescale(lastSamples, timeBase) : frameTicks;
                muxer.writePacket(new Packet(1, new byte[]{(byte) index, 0x21, 0x10}, pts, pts, duration, true));
            }
            muxer.finish();
        }
        var output = sink.toByteArray();
        MatroskaStructure.check(output);
        var discardPadding = new byte[]{0x75, (byte) 0xA2};
        assertEquals(lastSamples > 0, indexOf(output, 0, discardPadding) >= 0, "a DiscardPadding element");
        var result = MuxSupport.demux(output);
        var demuxed = result.packetsOf(result.tracks().getFirst());
        assertEquals(packets, demuxed.size());
        var demuxedBase = result.tracks().getFirst().timeBase();
        for (var index = 0; index < packets; index++) {
            var samples = demuxedBase.rescale(demuxed.get(index).duration(), Rational.timeBaseOf(rate));
            var expected = index == packets - 1 && lastSamples > 0 ? lastSamples : frameSamples;
            assertEquals(expected, samples, "duration of packet " + index + " in samples");
        }
    }

    /** Returns the offset of the first occurrence of a byte pattern at or after an offset, or -1. */
    private static int indexOf(byte[] data, int from, byte[] pattern) {
        outer:
        for (var i = Math.max(0, from); i + pattern.length <= data.length; i++) {
            for (var j = 0; j < pattern.length; j++) {
                if (data[i + j] != pattern[j]) {
                    continue outer;
                }
            }
            return i;
        }
        return -1;
    }

    private static AudioTrack pcmTrack(int id) {
        return AudioTrack.builder()
                .id(id)
                .codec(Codec.PCM_S16LE)
                .timeBase(Rational.timeBaseOf(48_000))
                .duration(-1)
                .sampleRate(48_000)
                .layout(ChannelLayout.MONO)
                .bitsPerSample(16)
                .skipSamples(0)
                .build();
    }

    private static HashMap<Integer, Integer> identity(ContainerProbe.Demuxed source, ContainerProbe.Demuxed result) {
        var map = new HashMap<Integer, Integer>();
        for (var index = 0; index < source.tracks().size(); index++) {
            map.put(source.tracks().get(index).id(), result.tracks().get(index).id());
        }
        return map;
    }
}
