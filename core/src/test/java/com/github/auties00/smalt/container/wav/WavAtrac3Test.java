package com.github.auties00.smalt.container.wav;

import com.github.auties00.smalt.audio.ChannelLayout;
import com.github.auties00.smalt.container.ContainerProbe;
import com.github.auties00.smalt.container.MuxSupport;
import com.github.auties00.smalt.container.matroska.MatroskaDemuxer;
import com.github.auties00.smalt.container.matroska.MatroskaMuxer;
import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.io.MediaSource;
import com.github.auties00.smalt.testkit.Conformance;
import com.github.auties00.smalt.testkit.Oracle;
import com.github.auties00.smalt.testkit.audio.AudioPipeline;
import com.github.auties00.smalt.track.AudioTrack;
import com.github.auties00.smalt.track.Codec;
import com.github.auties00.smalt.track.Packet;
import com.github.auties00.smalt.track.Rational;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Covers ATRAC3 and ATRAC3plus in WAVE ({@code .at3} files: format tag {@code 0x0270} and the ATRAC3plus
 * {@code WAVEFORMATEXTENSIBLE} sub-format, the {@code fact} chunk with the encoder delay of the PlayStation Portable
 * files, one frame of the block alignment per packet), in AVI and in Matroska ({@code A_MS/ACM}). The files are FFmpeg's
 * FATE ATRAC3 samples, two PSP game files of the FFmpeg samples archive and an AVI rewrap of a FATE sample; FFmpeg is
 * the reference: its codec names, its packet payloads, the {@code fact} count it reports as the duration, and its
 * decodes of the files Smalt writes, which must equal its decodes of the originals.
 */
@DisplayName("ATRAC3 and ATRAC3plus in WAVE, AVI and Matroska")
class WavAtrac3Test {
    record Read(AudioTrack track, List<Packet> packets) {
    }

    static Read demux(byte[] file) throws IOException, MediaException, InterruptedException {
        try (var demuxer = new WavDemuxer(MediaSource.of(file))) {
            var track = (AudioTrack) demuxer.tracks().getFirst();
            return new Read(track, AudioPipeline.packets(demuxer, track.id()));
        }
    }

    static byte[] bytes(String vector) throws IOException {
        return Files.readAllBytes(Conformance.vector(vector));
    }

    /**
     * Returns the payloads of the packets ffmpeg reads from the first audio stream of a file, concatenated.
     */
    static byte[] ffmpegPayload(java.nio.file.Path file) throws IOException {
        Oracle.assume(Oracle.Tool.FFMPEG);
        return Oracle.run(Oracle.Tool.FFMPEG, Duration.ofMinutes(2), List.of("-v", "error", "-i", file.toString(),
                "-map", "0:a:0", "-c", "copy", "-f", "data", "-"));
    }

    static byte[] concat(List<Packet> packets) {
        var out = new ByteArrayOutputStream();
        packets.forEach(packet -> out.writeBytes(packet.data()));
        return out.toByteArray();
    }

    static String ffprobeCodec(java.nio.file.Path file) throws IOException {
        Oracle.assume(Oracle.Tool.FFPROBE);
        return ContainerProbe.probe(file).streams().getFirst().codecName();
    }

    static long ffprobeDurationTs(java.nio.file.Path file) throws IOException {
        Oracle.assume(Oracle.Tool.FFPROBE);
        var output = new String(Oracle.run(Oracle.Tool.FFPROBE, Duration.ofMinutes(1), List.of("-v", "error",
                "-show_entries", "stream=duration_ts", "-of", "default=nw=1:nk=1", file.toString()))).trim();
        return Long.parseLong(output);
    }

    @Nested
    @DisplayName("WAVE")
    class Wave {
        @ParameterizedTest(name = "{0}")
        @CsvSource({
                "wav-fate-atrac3-mc_sich_at3_132_small.wav, ATRAC3, atrac3, 384, 1024",
                "wav-fate-atrac3-mc_sich_at3_066_small.wav, ATRAC3, atrac3, 192, 1024",
                "wav-samples-atrac3p-SND0.at3, ATRAC3PLUS, atrac3p, 280, 2048",
                "wav-samples-atrac3p-bgm01.at3, ATRAC3PLUS, atrac3p, 376, 2048",
        })
        @DisplayName("reads the codec ffprobe names, the format structure, and the frames ffmpeg reads")
        void reads(String vector, Codec codec, String ffmpegName, int frameBytes, int frameSamples) throws IOException,
                MediaException, InterruptedException {
            var file = bytes(vector);
            var read = demux(file);
            var track = read.track();
            assertEquals(codec, track.codec());
            assertEquals(ffmpegName, track.codec().displayName());
            assertEquals(ffmpegName, ffprobeCodec(Conformance.vector(vector)));
            assertArrayEquals(WavMuxerCodedTest.chunks(file).get("fmt "), track.codecConfig().orElseThrow(),
                    "the configuration is the fmt chunk as stored");
            assertEquals(44100, track.sampleRate());
            assertEquals(ChannelLayout.STEREO, track.layout().orElseThrow());
            assertEquals(Rational.timeBaseOf(44100), track.timeBase());
            assertArrayEquals(ffmpegPayload(Conformance.vector(vector)), concat(read.packets()),
                    "the bytes ffmpeg reads");
            for (var index = 0; index < read.packets().size(); index++) {
                var packet = read.packets().get(index);
                assertEquals((long) index * frameSamples, packet.pts());
                assertEquals(frameSamples, packet.duration());
                assertTrue(packet.data().length == frameBytes || index == read.packets().size() - 1,
                        "one frame per packet");
            }
        }

        @Test
        @DisplayName("takes the duration and the encoder delay from the fact chunk of a PSP file")
        void fact() throws IOException, MediaException, InterruptedException {
            var vector = "wav-samples-atrac3p-SND0.at3";
            var read = demux(bytes(vector));
            // fact: 564736 samples, 2192 samples of encoder delay
            assertEquals(564_736, read.track().duration());
            assertEquals(ffprobeDurationTs(Conformance.vector(vector)), read.track().duration());
            assertEquals(2192, read.track().skipSamples());
            assertEquals(77_560 / 280, read.packets().size());
        }

        @Test
        @DisplayName("counts the frames' samples, a truncated last frame included, without a fact chunk")
        void noFact() throws IOException, MediaException, InterruptedException {
            var read = demux(bytes("wav-fate-atrac3-mc_sich_at3_132_small.wav"));
            // 49940 bytes of data: 130 frames of 384 bytes and 20 bytes of a truncated one
            assertEquals(131, read.packets().size());
            assertEquals(20, read.packets().getLast().data().length);
            assertEquals(131 * 1024, read.track().duration());
            assertEquals(0, read.track().skipSamples());
        }

        @Test
        @DisplayName("seeks to the frame holding the target sample")
        void seek() throws IOException, MediaException, InterruptedException {
            var file = bytes("wav-samples-atrac3p-SND0.at3");
            var all = demux(file).packets();
            try (var demuxer = new WavDemuxer(MediaSource.of(file))) {
                // sample 5000 lies in the third frame (samples 4096 to 6143)
                demuxer.seek(5000L * 1_000_000 / 44100);
                var packet = demuxer.read();
                assertEquals(4096, packet.pts());
                assertArrayEquals(all.get(2).data(), packet.data());
                demuxer.seek(0);
                assertEquals(0, demuxer.read().pts());
                demuxer.seek(60_000_000);
                assertNull(demuxer.read());
            }
        }

        @ParameterizedTest(name = "{0}")
        @CsvSource({
                "wav-fate-atrac3-mc_sich_at3_066_small.wav",
                "wav-samples-atrac3p-SND0.at3",
        })
        @Test
        @DisplayName("rejects a format without a block alignment")
        void invalid() throws IOException {
            var file = bytes("wav-fate-atrac3-mc_sich_at3_132_small.wav").clone();
            // nBlockAlign of the fmt chunk
            file[12 + 8 + 12] = 0;
            file[12 + 8 + 13] = 0;
            assertThrows(MediaException.Malformed.class, () -> demux(file));
        }
    }

    @Nested
    @DisplayName("Matroska")
    class Matroska {
        @ParameterizedTest(name = "{0}")
        @CsvSource({
                "wav-fate-atrac3-mc_sich_at3_132_small.wav",
                "wav-samples-atrac3p-bgm01.at3",
        })
        @DisplayName("carries the format structure as A_MS/ACM, which Smalt and ffmpeg read back")
        void remux(String vector) throws Exception {
            var source = demux(bytes(vector));
            var file = MuxSupport.toMemory(List.of(source.track()), source.packets(), MatroskaMuxer::new);
            try (var demuxer = new MatroskaDemuxer(MediaSource.of(file))) {
                var track = (AudioTrack) demuxer.tracks().getFirst();
                assertEquals(source.track().codec(), track.codec());
                assertArrayEquals(source.track().codecConfig().orElseThrow(), track.codecConfig().orElseThrow());
                assertEquals(44100, track.sampleRate());
                var packets = AudioPipeline.packets(demuxer, track.id());
                assertEquals(source.packets().size(), packets.size());
                for (var index = 0; index < packets.size(); index++) {
                    assertArrayEquals(source.packets().get(index).data(), packets.get(index).data());
                }
            }
            var path = MuxSupport.save("atrac-" + vector + ".mkv", file);
            var text = new String(file, java.nio.charset.StandardCharsets.ISO_8859_1);
            assertTrue(text.contains("A_MS/ACM"));
            assertFalse(text.contains("A_REAL/ATRC"));
            assertEquals(source.track().codec().displayName(), ffprobeCodec(path));
            assertArrayEquals(ffmpegPayload(Conformance.vector(vector)), ffmpegPayload(path));
            assertArrayEquals(Oracle.decodeAudio(Conformance.vector(vector)), Oracle.decodeAudio(path),
                    "ffmpeg's decode of the written file");
        }

        @Test
        @DisplayName("keeps A_REAL/ATRC for ATRAC3 of a RealAudio configuration")
        void realAudio() throws Exception {
            var config = new byte[]{0x2E, 0x72, 0x61, (byte) 0xFD, 0, 5, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0,
                    0, 0, 0};
            var track = AudioTrack.builder().codec(Codec.ATRAC3).timeBase(Rational.timeBaseOf(44100)).sampleRate(44100)
                    .layout(ChannelLayout.STEREO).codecConfig(config).build();
            var file = MuxSupport.toMemory(List.of(track), List.of(new Packet(track.id(), new byte[384], 0, 0, 1024,
                    true)), MatroskaMuxer::new);
            assertTrue(new String(file, java.nio.charset.StandardCharsets.ISO_8859_1).contains("A_REAL/ATRC"));
            try (var demuxer = new MatroskaDemuxer(MediaSource.of(file))) {
                assertEquals(Codec.ATRAC3, demuxer.tracks().getFirst().codec());
                assertArrayEquals(config, demuxer.tracks().getFirst().codecConfig().orElseThrow());
            }
        }
    }

    @Test
    @DisplayName("maps the format tag and the sub-format GUID to the codecs")
    void mapping() throws IOException, MediaException.Malformed {
        var at3 = WavMuxerCodedTest.chunks(bytes("wav-fate-atrac3-mc_sich_at3_132_small.wav")).get("fmt ");
        var at3p = WavMuxerCodedTest.chunks(bytes("wav-samples-atrac3p-SND0.at3")).get("fmt ");
        var formats = Map.of(Codec.ATRAC3, at3, Codec.ATRAC3PLUS, at3p);
        for (var entry : formats.entrySet()) {
            var codec = entry.getKey();
            var structure = entry.getValue();
            var format = com.github.auties00.smalt.container.internal.WaveFormat.parse(structure, structure.length);
            assertEquals(codec, format.codec());
            assertTrue(com.github.auties00.smalt.container.internal.WaveFormat.isAtracStructure(codec, structure));
            assertFalse(com.github.auties00.smalt.container.internal.WaveFormat.isAtracStructure(
                    codec == Codec.ATRAC3 ? Codec.ATRAC3PLUS : Codec.ATRAC3, structure));
        }
        // the sub-format GUID is written back as read
        var format = com.github.auties00.smalt.container.internal.WaveFormat.parse(at3p, at3p.length);
        var out = new com.github.auties00.smalt.internal.io.ByteWriter(format.size(true));
        format.write(out, true);
        assertArrayEquals(Arrays.copyOfRange(at3p, 24, 40), Arrays.copyOfRange(out.toByteArray(), 24, 40));
    }
}
