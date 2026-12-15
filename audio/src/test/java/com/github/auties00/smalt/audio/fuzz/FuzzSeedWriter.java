package com.github.auties00.smalt.audio.fuzz;

import com.github.auties00.smalt.audio.AudioBuffer;
import com.github.auties00.smalt.audio.ChannelLayout;
import com.github.auties00.smalt.audio.mp3.Mp3Encoder;
import com.github.auties00.smalt.audio.mp3.Mp3EncoderOptions;
import com.github.auties00.smalt.audio.opus.OpusBandwidth;
import com.github.auties00.smalt.audio.opus.OpusEncoder;
import com.github.auties00.smalt.audio.opus.OpusEncoderOptions;
import com.github.auties00.smalt.audio.opus.OpusPackets;
import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.testkit.Codecs;
import com.github.auties00.smalt.testkit.fuzz.FuzzPackets;
import com.github.auties00.smalt.testkit.fuzz.FuzzSeeds;
import com.github.auties00.smalt.track.Codec;
import java.io.IOException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static com.github.auties00.smalt.testkit.fuzz.FuzzSeeds.ffmpeg;
import static com.github.auties00.smalt.testkit.fuzz.FuzzSeeds.tone;
import static com.github.auties00.smalt.testkit.fuzz.FuzzSeeds.write;

/**
 * Writes the committed seeds of the audio fuzz targets (tools/fuzz/README.md): short tones encoded by ffmpeg and
 * converted to the packet format through Smalt's demuxers, single Opus packets taken from such streams or
 * joined by {@link OpusPackets#merge}, a DRED packet of Smalt's Opus encoder, quality extension packets of it, and
 * wideband SILK streams of it for the bandwidth extension, and MP3 streams of Smalt's encoder with intensity stereo,
 * mixed blocks and free format.
 * Runs only with {@code -Dsmalt.fuzz.writeSeeds=true}.
 */
@EnabledIfSystemProperty(named = "smalt.fuzz.writeSeeds", matches = "true",
        disabledReason = "[opt-in:fuzz-seeds] runs only with -Dsmalt.fuzz.writeSeeds=true")
class FuzzSeedWriter {
    @Test
    @DisplayName("writes the seeds of the audio decoder targets")
    void seeds() throws IOException, MediaException, InterruptedException {
        seed("opus", "valid-mono.bin", Codec.OPUS, ffmpeg("opus", tone(48000, 0.1), "-c:a", "libopus", "-b:a", "12k"));
        seed("opus", "valid-surround.bin", Codec.OPUS, ffmpeg("opus", tone(48000, 0.06), "-ac", "6", "-c:a",
                "libopus", "-b:a", "48k", "-mapping_family", "1"));
        seed("opus", "valid-celt-fec.bin", Codec.OPUS, ffmpeg("opus", tone(48000, 0.1), "-c:a", "libopus",
                "-b:a", "64k", "-application", "lowdelay", "-frame_duration", "5"));
        seed("vorbis", "valid-mono.bin", Codec.VORBIS, ffmpeg("ogg", tone(8000, 0.2), "-c:a", "libvorbis", "-q:a", "0"));
        seed("vorbis", "valid-stereo.bin", Codec.VORBIS, ffmpeg("ogg", tone(44100, 0.05), "-ac", "2", "-c:a",
                "libvorbis"));
        seed("flac", "valid-mono.bin", Codec.FLAC, ffmpeg("flac", tone(8000, 0.1), "-c:a", "flac"));
        seed("flac", "valid-stereo-24.bin", Codec.FLAC, ffmpeg("flac", tone(48000, 0.02), "-ac", "2", "-c:a", "flac",
                "-sample_fmt", "s32", "-bits_per_raw_sample", "24", "-lpc_type", "cholesky"));
        // 32-bit stereo, with the options bit that asks for the integrity check
        write(AudioFuzzTest.class, "flac", "valid-stereo-32.bin", FuzzSeeds.packets(ffmpeg("flac", tone(48000, 0.02),
                "-ac", "2", "-c:a", "flac", "-sample_fmt", "s32", "-bits_per_raw_sample", "32", "-strict", "experimental"),
                Codec.FLAC, 2, 12));
        seed("alac", "valid-mono.bin", Codec.ALAC, ffmpeg("m4a", tone(8000, 0.2), "-c:a", "alac"));
        // Apple's 32-bit encode (tools/testdata/alac-oracle), the packets copied into an M4A
        seed("alac", "valid-mono-32.bin", Codec.ALAC, ffmpeg("m4a", List.of("-i",
                Path.of("src/test/resources/com/github/auties00/smalt/audio/alac/apple/alac32-mono.caf").toAbsolutePath()
                        .toString()), "-c:a", "copy"));
        seed("alac", "valid-stereo-24.bin", Codec.ALAC, ffmpeg("m4a", tone(44100, 0.05), "-ac", "2", "-c:a", "alac",
                "-sample_fmt", "s32p"));
        seed("mp3", "valid-mono.bin", Codec.MP3, ffmpeg("mp3", tone(8000, 0.3), "-c:a", "libmp3lame", "-b:a", "8k"));
        seed("mp3", "valid-joint-stereo.bin", Codec.MP3, ffmpeg("mp3", tone(44100, 0.1), "-ac", "2", "-c:a",
                "libmp3lame", "-b:a", "64k"));
    }

    @Test
    @DisplayName("writes the seeds of the MP3 target that Smalt's encoder codes with its optional tools")
    void mp3Tools() throws Exception {
        // intensity stereo with mid/side stereo, mixed blocks around a transient, and free format; the free-format
        // seed starts with a packet of two frames, whose size the decoder finds from the second header
        mp3("valid-intensity-stereo.bin", Mp3EncoderOptions.builder().cbr(64_000).intensityStereo(true).build(), false);
        mp3("valid-mixed-blocks.bin", Mp3EncoderOptions.builder().format(22_050, ChannelLayout.STEREO).cbr(64_000)
                .mixedBlocks(true).build(), false);
        mp3("valid-free-format.bin", Mp3EncoderOptions.builder().format(22_050, ChannelLayout.STEREO).cbr(37_000)
                .freeFormat(true).build(), true);
    }

    /**
     * Writes an MP3 seed of the first packets Smalt's encoder codes from a tone with a noise burst.
     */
    private static void mp3(String name, Mp3EncoderOptions options, boolean joinFirst) throws Exception {
        var rate = options.sampleRate();
        var length = rate / 5;
        var planes = new float[2][length];
        var random = new java.util.SplittableRandom(1);
        for (var c = 0; c < 2; c++) {
            for (var i = 0; i < length; i++) {
                var burst = i > length / 3 && i < length / 2 ? 0.5 * (random.nextDouble() - 0.5) : 0;
                planes[c][i] = (float) (0.3 * Math.sin(2 * Math.PI * (440 + 110 * c) * i / rate) + burst
                        + 0.05 * Math.sin(2 * Math.PI * 7000 * i / rate));
            }
        }
        var packets = new ArrayList<byte[]>();
        try (var encoder = new Mp3Encoder(options)) {
            Codecs.encode(encoder, new AudioBuffer(ChannelLayout.STEREO, rate, planes, length),
                    packet -> packets.add(packet.data()));
            Codecs.finish(encoder, packet -> packets.add(packet.data()));
        }
        var parts = new ArrayList<FuzzPackets.Part>();
        if (joinFirst) {
            var joined = new byte[packets.get(0).length + packets.get(1).length];
            System.arraycopy(packets.get(0), 0, joined, 0, packets.get(0).length);
            System.arraycopy(packets.get(1), 0, joined, packets.get(0).length, packets.get(1).length);
            packets.set(1, joined);
            packets.removeFirst();
        }
        for (var i = 0; i < Math.min(packets.size(), 8); i++) {
            parts.add(new FuzzPackets.Part(packets.get(i), true));
        }
        write(AudioFuzzTest.class, "mp3", name, FuzzPackets.audio(0, rate, 2, 0, new byte[0], parts));
    }

    @Test
    @DisplayName("writes the seeds of the ALAC encoder target")
    void alacEncoder() throws IOException {
        write(AudioFuzzTest.class, "alacEncoder", "valid-stereo-16.bin", alacSeed(new byte[]{0, 1, 0}, 3000, false));
        write(AudioFuzzTest.class, "alacEncoder", "valid-surround-24.bin", alacSeed(new byte[]{2, 5, 2}, 500, false));
        write(AudioFuzzTest.class, "alacEncoder", "valid-mono-32-fast.bin", alacSeed(new byte[]{3, 0, 7}, 5000, true));
        write(AudioFuzzTest.class, "alacEncoder", "valid-stereo-20-noise.bin", alacSeed(new byte[]{1, 1, 4}, 2100,
                true));
    }

    /** Builds an ALAC encoder seed: the format bytes, then a triangle wave or the noise of a linear congruence. */
    private static byte[] alacSeed(byte[] header, int frames, boolean noise) {
        var bits = new int[]{16, 20, 24, 32}[header[0] & 3];
        var channels = (header[1] & 7) + 1;
        var out = java.nio.ByteBuffer.allocate(3 + 4 * frames * channels).order(java.nio.ByteOrder.LITTLE_ENDIAN);
        out.put(header);
        var state = 12345L;
        for (var i = 0; i < frames; i++) {
            for (var c = 0; c < channels; c++) {
                if (noise) {
                    state = (state * 1103515245L + 12345) & 0xFFFF_FFFFL;
                    out.putInt((int) (state - (1L << 31)));
                } else {
                    out.putInt((int) ((i * (7L + c) * 131 % 2001 - 1000) * ((1 << (bits - 3)) / 1000)));
                }
            }
        }
        return out.array();
    }

    @Test
    @DisplayName("writes the seeds of the Opus packet target")
    void opusPackets() throws IOException, MediaException, InterruptedException {
        var silk = packets(ffmpeg("opus", tone(16000, 0.1), "-c:a", "libopus", "-b:a", "8k", "-application", "voip"));
        var celt = packets(ffmpeg("opus", tone(48000, 0.1), "-c:a", "libopus", "-b:a", "64k", "-application",
                "lowdelay", "-frame_duration", "5"));
        var hybrid = packets(ffmpeg("opus", tone(48000, 0.1), "-ac", "2", "-c:a", "libopus", "-b:a", "24k",
                "-application", "voip", "-frame_duration", "60"));
        write(AudioFuzzTest.class, "opusPackets", "valid-silk.bin", silk.get(2));
        write(AudioFuzzTest.class, "opusPackets", "valid-celt.bin", celt.get(2));
        write(AudioFuzzTest.class, "opusPackets", "valid-hybrid-stereo.bin", hybrid.get(1));
        // two frames of one size join into a code 1 packet, frames of several sizes into a code 2 or 3 packet
        write(AudioFuzzTest.class, "opusPackets", "valid-code1.bin", OpusPackets.merge(List.of(celt.get(3),
                celt.get(3))));
        write(AudioFuzzTest.class, "opusPackets", "valid-code2.bin", OpusPackets.merge(List.of(celt.get(3),
                celt.get(4))));
        write(AudioFuzzTest.class, "opusPackets", "valid-code3.bin", OpusPackets.merge(celt.subList(2, 8)));
    }

    @Test
    @DisplayName("writes the seed of the Opus DRED target")
    void opusDred() throws IOException, MediaException, InterruptedException {
        // a second of a voiced 140 Hz tone at 48 kHz through Smalt's encoder with one second of DRED, which takes
        // bitrate only with an expected loss: the first packet from 600 ms on that carries the redundancy, whose
        // latents then cover the tone before it
        var encoder = new OpusEncoder(OpusEncoderOptions.forVoip(48000, 1).toBuilder().bitrate(32000)
                .packetLossPercent(20).dredDurationMillis(1000).build());
        var pcm = new float[48000];
        for (var i = 0; i < pcm.length; i++) {
            var t = i / 48000.0;
            var sample = 0.0;
            for (var h = 1; h <= 8; h++) {
                sample += Math.sin(2 * Math.PI * 140 * h * t) / h;
            }
            pcm[i] = (float) (0.2 * sample * (0.6 + 0.4 * Math.sin(2 * Math.PI * 3 * t)));
        }
        var packet = new byte[OpusEncoder.maxPacketBytes()];
        byte[] previous = null;
        for (var frame = 0; frame < pcm.length / 960; frame++) {
            var length = encoder.encode(pcm, frame * 960, 960, packet, 0, packet.length);
            if (frame >= 30 && OpusPackets.hasDred(packet, 0, length)) {
                var current = java.util.Arrays.copyOf(packet, length);
                if (previous == null) {
                    previous = current;
                    continue;
                }
                write(AudioFuzzTest.class, "opusDred", "valid-dred48.bin", previous);
                // two DRED packets joined by the repacketizer: both frames carry extension 126, so libopus 1.6's
                // extension writer codes the second one as a "Repeat These Extensions" (id 2) of the first
                write(AudioFuzzTest.class, "opusDred", "valid-dred48-repeat.bin",
                        OpusPackets.merge(List.of(previous, current)));
                return;
            }
        }
        throw new AssertionError("fewer than two packets carry DRED");
    }

    @Test
    @DisplayName("writes the seeds of the Opus quality extension target")
    void opusQext() throws IOException, InterruptedException {
        // a chord with harmonics up to 40 kHz through Smalt's encoder with the quality extension: a 20 ms packet at
        // 96 kHz (extra bands up to 48 kHz), one at 48 kHz (20 to 24 kHz), and a 40 ms packet whose two frames each
        // carry extension 124
        write(AudioFuzzTest.class, "opusQext", "valid-qext96.bin", qextPackets(96000, 20000).get(3));
        write(AudioFuzzTest.class, "opusQext", "valid-qext48.bin", qextPackets(48000, 20000).get(3));
        write(AudioFuzzTest.class, "opusQext", "valid-qext96-40ms.bin", qextPackets(96000, 40000).get(2));
    }

    // the stereo packets of Smalt's encoder with the quality extension at 512 kb/s
    private static List<byte[]> qextPackets(int rate, int frameMicros) throws InterruptedException {
        var encoder = new OpusEncoder(OpusEncoderOptions.builder().format(rate, 2).bitrate(512000)
                .frameDurationMicros(frameMicros).qualityExtension(true).build());
        var frame = encoder.frameSize();
        var pcm = new float[2 * frame * 6];
        for (var i = 0; i < pcm.length / 2; i++) {
            var t = (double) i / rate;
            var sample = 0.0;
            for (var h = 1; h <= 20; h++) {
                sample += Math.sin(2 * Math.PI * 1990 * h * t) / h;
            }
            pcm[2 * i] = (float) (0.2 * sample);
            pcm[2 * i + 1] = (float) (0.15 * sample);
        }
        var packets = new java.util.ArrayList<byte[]>();
        var packet = new byte[OpusEncoder.maxQualityExtensionPacketBytes() * 2];
        for (var f = 0; f < 6; f++) {
            var length = encoder.encode(pcm, 2 * f * frame, frame, packet, 0, packet.length);
            packets.add(java.util.Arrays.copyOf(packet, length));
        }
        return packets;
    }

    @Test
    @DisplayName("writes the seeds of the Opus bandwidth extension target")
    void opusBwe() throws IOException, InterruptedException {
        // wideband SILK packets of Smalt's encoder, which the decoder extends at 48 kHz: 20 ms mono at complexity 7
        // with a concealed frame after every packet (options 3 | 8), and 10 ms stereo at complexity 4 with a reset
        // halfway (options 0x10)
        write(AudioFuzzTest.class, "opusBwe", "valid-silk-wb.bin", FuzzPackets.audio(3 | 8, 48000, 1, 0, null,
                silkPackets(1, 20000)));
        write(AudioFuzzTest.class, "opusBwe", "valid-silk-wb-stereo-10ms.bin", FuzzPackets.audio(0x10, 48000, 2, 0,
                null, silkPackets(2, 10000)));
    }

    // 12 packets of a voiced 180 Hz tone through Smalt's encoder in VoIP mode, capped at wideband
    private static List<FuzzPackets.Part> silkPackets(int channels, int frameMicros) throws InterruptedException {
        var encoder = new OpusEncoder(OpusEncoderOptions.forVoip(48000, channels).toBuilder().bitrate(16000 * channels)
                .maxBandwidth(OpusBandwidth.WIDEBAND)
                .frameDurationMicros(frameMicros).build());
        var frame = encoder.frameSize();
        var pcm = new float[channels * frame * 12];
        for (var i = 0; i < pcm.length / channels; i++) {
            var t = i / 48000.0;
            var sample = 0.0;
            for (var h = 1; h <= 10; h++) {
                sample += Math.sin(2 * Math.PI * 180 * h * t) / h;
            }
            for (var c = 0; c < channels; c++) {
                pcm[channels * i + c] = (float) ((0.2 - 0.05 * c) * sample);
            }
        }
        var parts = new java.util.ArrayList<FuzzPackets.Part>();
        var packet = new byte[OpusEncoder.maxPacketBytes()];
        for (var f = 0; f < 12; f++) {
            var length = encoder.encode(pcm, channels * f * frame, frame, packet, 0, packet.length);
            if ((packet[0] & 0xFF) >> 3 > 11) {
                throw new AssertionError("packet " + f + " is not SILK-only");
            }
            parts.add(new FuzzPackets.Part(java.util.Arrays.copyOf(packet, length), true));
        }
        return parts;
    }

    // the packets of the Opus track of a file, as the packet format stores them
    private static List<byte[]> packets(Path file) throws IOException, MediaException, InterruptedException {
        return FuzzPackets.parse(FuzzSeeds.packets(file, Codec.OPUS, 0, 12), FuzzPackets.AUDIO_FIELDS).packets()
                .stream().map(FuzzPackets.Part::data).toList();
    }

    private static void seed(String method, String name, Codec codec, Path file) throws IOException, MediaException,
            InterruptedException {
        write(AudioFuzzTest.class, method, name, FuzzSeeds.packets(file, codec, 0, 12));
    }
}
