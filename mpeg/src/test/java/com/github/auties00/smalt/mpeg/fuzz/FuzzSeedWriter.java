package com.github.auties00.smalt.mpeg.fuzz;

import com.github.auties00.smalt.audio.AudioBuffer;
import com.github.auties00.smalt.audio.ChannelLayout;
import com.github.auties00.smalt.audio.aac.AacDynamicRangeProfile;
import com.github.auties00.smalt.audio.aac.AacEncoder;
import com.github.auties00.smalt.audio.aac.AacEncoderOptions;
import com.github.auties00.smalt.audio.aac.AacMixLevel;
import com.github.auties00.smalt.audio.aac.AacProfile;
import com.github.auties00.smalt.audio.aac.internal.AudioSpecificConfig;
import com.github.auties00.smalt.audio.aac.internal.usac.UsacTestStream;
import com.github.auties00.smalt.container.Containers;
import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.image.RgbaPicture;
import com.github.auties00.smalt.image.ChromaFormat;
import com.github.auties00.smalt.image.ColorInfo;
import com.github.auties00.smalt.image.ops.ImageOps;
import com.github.auties00.smalt.image.gainmap.GainMap;
import com.github.auties00.smalt.image.gainmap.GainMapChannel;
import com.github.auties00.smalt.image.gainmap.GainMapMetadata;
import com.github.auties00.smalt.image.heic.HeicAuxiliaryPicture;
import com.github.auties00.smalt.image.heic.HeicCodec;
import com.github.auties00.smalt.image.heic.HeicEncoder;
import com.github.auties00.smalt.image.heic.HeicEncoderOptions;
import com.github.auties00.smalt.internal.bits.MsbBitWriter;
import com.github.auties00.smalt.internal.sei.MetadataSeiCases;
import com.github.auties00.smalt.internal.sei.SeiWriter;
import com.github.auties00.smalt.io.MediaSink;
import com.github.auties00.smalt.io.MediaSource;
import com.github.auties00.smalt.testkit.Codecs;
import com.github.auties00.smalt.testkit.DolbyVisionRpus;
import com.github.auties00.smalt.testkit.Fixtures;
import com.github.auties00.smalt.testkit.HeifBuilder;
import com.github.auties00.smalt.testkit.HevcAccessUnit;
import com.github.auties00.smalt.testkit.Skip;
import com.github.auties00.smalt.testkit.UnciSeeds;
import com.github.auties00.smalt.testkit.fuzz.FuzzPackets;
import com.github.auties00.smalt.testkit.fuzz.FuzzSeeds;
import com.github.auties00.smalt.track.Codec;
import com.github.auties00.smalt.track.VideoTrack;
import com.github.auties00.smalt.video.hevc.encoder.HevcEncoderSpeed;
import java.io.IOException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;

import java.io.ByteArrayOutputStream;
import java.net.URISyntaxException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static com.github.auties00.smalt.testkit.fuzz.FuzzSeeds.copy;
import static com.github.auties00.smalt.testkit.fuzz.FuzzSeeds.ffmpeg;
import static com.github.auties00.smalt.testkit.fuzz.FuzzSeeds.tone;
import static com.github.auties00.smalt.testkit.fuzz.FuzzSeeds.video;
import static com.github.auties00.smalt.testkit.fuzz.FuzzSeeds.write;

/**
 * Writes the committed seeds of the mpeg fuzz targets (tools/fuzz/README.md): short streams encoded by ffmpeg and
 * converted to the packet format through Smalt's demuxers, H.264 parameter sets made by ffmpeg (and from a
 * separate-color-plane test stream), HEIF stills built with the test kit's {@link HeifBuilder} around x265 and x264
 * pictures and uncompressed pixels, HEIC files of the HEIC encoder, USAC streams switching between the time-warped
 * MDCT and the linear prediction domain coder (written by {@link UsacTestStream}), AAC with loudness, dynamic range
 * and downmix metadata (from Smalt's encoder), and the scalable and alpha H.264 test streams, one NAL unit per
 * packet. Runs only with {@code -Dsmalt.fuzz.writeSeeds=true}.
 */
@EnabledIfSystemProperty(named = "smalt.fuzz.writeSeeds", matches = "true",
        disabledReason = "[opt-in:fuzz-seeds] runs only with -Dsmalt.fuzz.writeSeeds=true")
class FuzzSeedWriter {
    @Test
    @DisplayName("writes the seeds of the video decoder targets")
    void videos() throws IOException, MediaException, InterruptedException {
        seed("h264", "valid-baseline-mp4.bin", Codec.H264, ffmpeg("mp4", video(32, 32, 3), "-c:v", "libx264",
                "-preset", "ultrafast", "-profile:v", "baseline"));
        seed("h264", "valid-high-bframes-cabac.bin", Codec.H264, ffmpeg("mp4", video(48, 32, 4), "-c:v", "libx264",
                "-preset", "medium", "-bf", "2", "-refs", "2", "-x264-params", "weightb=1:b-pyramid=normal"));
        seed("h264", "valid-annexb-interlaced.bin", Codec.H264, ffmpeg("ts", video(32, 64, 2), "-c:v", "libx264",
                "-preset", "ultrafast", "-flags", "+ildct+ilme", "-x264-params", "tff=1"));
        seed("h264", "valid-high10-8x8.bin", Codec.H264, ffmpeg("mp4", video(32, 32, 2), "-c:v", "libx264",
                "-preset", "fast", "-pix_fmt", "yuv420p10le", "-x264-params", "8x8dct=1"));
        seed("h264", "valid-high422-cabac.bin", Codec.H264, ffmpeg("mp4", video(32, 32, 3), "-c:v", "libx264",
                "-preset", "fast", "-pix_fmt", "yuv422p", "-bf", "1", "-x264-params", "8x8dct=1:weightb=1"));
        seed("h264", "valid-high422-10-mbaff-cavlc.bin", Codec.H264, ffmpeg("ts", video(32, 64, 2), "-c:v",
                "libx264", "-preset", "ultrafast", "-pix_fmt", "yuv422p10le", "-flags", "+ildct+ilme",
                "-x264-params", "tff=1:cabac=0"));
        seed("h264", "valid-high444-cabac-8x8-wp.bin", Codec.H264, ffmpeg("mp4", video(32, 32, 4), "-c:v",
                "libx264", "-preset", "fast", "-pix_fmt", "yuv444p", "-bf", "2", "-x264-params",
                "8x8dct=1:weightp=2:weightb=1"));
        seed("h264", "valid-high444-10-mbaff-cavlc.bin", Codec.H264, ffmpeg("ts", video(32, 64, 2), "-c:v",
                "libx264", "-preset", "ultrafast", "-pix_fmt", "yuv444p10le", "-flags", "+ildct+ilme",
                "-x264-params", "tff=1:cabac=0"));
        seed("h264", "valid-lossless-rgb.bin", Codec.H264, ffmpeg("mp4", video(32, 32, 3), "-c:v", "libx264rgb",
                "-preset", "fast", "-bf", "1", "-qp", "0"));
        seed("h264", "valid-lossless-420-cavlc.bin", Codec.H264, ffmpeg("mp4", video(32, 32, 3), "-c:v",
                "libx264", "-preset", "fast", "-pix_fmt", "yuv420p", "-qp", "0", "-x264-params", "cabac=0"));
        write(MpegFuzzTest.class, "h264", "valid-separate-planes.bin",
                FuzzPackets.video(0, 96, 64, null, separatePlaneUnits(3)));
        seed("hevc", "valid-main-mp4.bin", Codec.HEVC, ffmpeg("mp4", video(64, 64, 3), "-c:v", "libx265",
                "-preset", "ultrafast", "-x265-params", "log-level=0:bframes=1"));
        seed("hevc", "valid-main10-annexb.bin", Codec.HEVC, ffmpeg("ts", video(64, 32, 2), "-c:v", "libx265",
                "-preset", "fast", "-pix_fmt", "yuv420p10le", "-x265-params", "log-level=0:sao=1:amp=1"));
    }

    @Test
    @DisplayName("writes the seeds of the AAC and AMR decoder targets")
    void audios() throws IOException, MediaException, InterruptedException {
        seed("aac", "valid-lc-m4a.bin", Codec.AAC, ffmpeg("m4a", tone(8000, 0.3), "-c:a", "aac", "-b:a", "16k"));
        seed("aac", "valid-lc-stereo-adts.bin", Codec.AAC, ffmpeg("aac", tone(44100, 0.1), "-ac", "2",
                "-c:a", "aac", "-b:a", "64k"));
        seed("aac", "valid-stereo-tools.bin", Codec.AAC, ffmpeg("m4a", tone(16000, 0.2), "-ac", "2", "-c:a",
                "aac", "-b:a", "24k", "-aac_pns", "1", "-aac_is", "1", "-aac_ms", "1", "-aac_tns", "1"));
        seed("amrNb", "valid-nb.bin", Codec.AMR_NB, ffmpeg("amr", tone(8000, 0.2), "-c:a", "libopencore_amrnb",
                "-ar", "8000", "-b:a", "12.2k"));
        seed("amrWb", "valid-wb.bin", Codec.AMR_WB, ffmpeg("amr", tone(16000, 0.2), "-c:a", "libvo_amrwbenc",
                "-ar", "16000"));
        // the frame-blocks of the multichannel behavior samples (tools/testdata/behavior/make-amr-mc-samples.py)
        var amr = Path.of("..", "core", "src", "test", "resources", "samples", "amr");
        seed("amrNb", "valid-nb-stereo.bin", Codec.AMR_NB, amr.resolve("nb-stereo.amr"));
        seed("amrWb", "valid-wb-3ch.bin", Codec.AMR_WB, amr.resolve("wb-3ch.awb"));
    }

    @Test
    @DisplayName("writes the seeds of the AC-3 and E-AC-3 decoder targets")
    void dolbyAudios() throws IOException, MediaException, InterruptedException {
        seed("ac3", "valid-stereo.bin", Codec.AC3, ffmpeg("mkv", tone(48000, 0.1), "-ac", "2", "-c:a", "ac3",
                "-b:a", "96k"));
        seed("ac3", "valid-surround.bin", Codec.AC3, ffmpeg("mkv", tone(48000, 0.06), "-ac", "6", "-c:a", "ac3",
                "-b:a", "192k"));
        seed("eac3", "valid-stereo.bin", Codec.EAC3, ffmpeg("mkv", tone(48000, 0.1), "-ac", "2", "-c:a", "eac3",
                "-b:a", "96k"));
    }

    @Test
    @DisplayName("writes the seeds of the AAC metadata target")
    void aacMetadata() throws Exception {
        // 5.1 and HE-AAC stereo with every kind of metadata Smalt's encoder writes: dynamic_range_info, the MPEG-4
        // ancillary data with downmixing levels and heavy compression, and the uniDrc() loudness payloads
        var surround = AacEncoderOptions.builder().format(48000, ChannelLayout.SURROUND_5_1).bitrate(192000)
                .programLoudness(-20).samplePeak(-3).dynamicRangeProfile(AacDynamicRangeProfile.FILM_STANDARD)
                .heavyCompressionProfile(AacDynamicRangeProfile.SPEECH)
                .downmixLevels(AacMixLevel.MINUS_4_5_DB, AacMixLevel.MINUS_6_DB).build();
        writeMetadataSeed("valid-51-metadata.bin", surround, 2);
        var highEfficiency = AacEncoderOptions.builder().format(48000, ChannelLayout.STEREO).bitrate(48000)
                .profile(AacProfile.HE).programLoudness(-16)
                .dynamicRangeProfile(AacDynamicRangeProfile.MUSIC_LIGHT).build();
        writeMetadataSeed("valid-he-loudness.bin", highEfficiency, 0x18);
    }

    /**
     * Encodes 0.2 s of tones with the options and writes them as a seed of the AAC metadata target.
     */
    private static void writeMetadataSeed(String name, AacEncoderOptions options, int flags) throws Exception {
        var channels = options.layout().channels();
        var frames = options.sampleRate() / 5;
        var planes = new float[channels][frames];
        for (var channel = 0; channel < channels; channel++) {
            for (var n = 0; n < frames; n++) {
                planes[channel][n] = (float) ((n < frames / 2 ? 0.5 : 0.01)
                        * Math.sin(2 * Math.PI * (220 * (channel + 1)) * n / options.sampleRate()));
            }
        }
        var parts = new ArrayList<FuzzPackets.Part>();
        try (var encoder = new AacEncoder(options)) {
            var buffer = new AudioBuffer(options.layout(), options.sampleRate(), planes, frames);
            Codecs.encode(encoder, buffer, packet -> parts.add(new FuzzPackets.Part(packet.data(), true)));
            Codecs.finish(encoder, packet -> parts.add(new FuzzPackets.Part(packet.data(), true)));
            write(MpegFuzzTest.class, "aacMetadata", name, FuzzPackets.audio(flags, options.sampleRate(), channels, 0,
                    encoder.codecConfig().orElseThrow(), parts));
        }
    }

    @Test
    @DisplayName("writes the USAC seeds of the AAC target with the libxaac encoder")
    void usac() throws Exception {
        var encoder = System.getProperty("smalt.fuzz.xaacenc");
        Skip.unless(encoder != null, "opt-in:fuzz-seeds",
                "needs -Dsmalt.fuzz.xaacenc naming the libxaac encoder (xaacenc)");
        // the frequency domain coder in stereo, the switched coder with eSBR and MPEG-D DRC (the encoder reads
        // impd_drc_config_params.txt of libxaac's test/encoder from its working directory, copied from the
        // encoder's directory), and the switched coder with eSBR and MPEG Surround 2-1-2
        usacSeed(encoder, "valid-usac-fd-stereo.bin", 48000, 2, "-usac:1", "-br:64000");
        usacSeed(encoder, "valid-usac-switched-esbr-drc.bin", 32000, 1, "-usac:0", "-ccfl_idx:3", "-br:16000",
                "-drc:1");
        usacSeed(encoder, "valid-usac-mps212.bin", 48000, 2, "-usac:0", "-mps:1", "-ccfl_idx:3", "-br:32000");
    }

    @Test
    @DisplayName("writes the USAC seeds of the AAC target that switch between the time-warped MDCT and the LPD coder")
    void usacTimeWarped() throws IOException {
        // the synthetic streams of the transition tests, with warp contours and the bass postfilter
        for (var length : new int[]{1024, 768}) {
            var plan = new UsacTestStream.Plan(length, true, true, true, 11, UsacTestStream.TRANSITIONS);
            var parts = new ArrayList<FuzzPackets.Part>();
            for (var unit : UsacTestStream.accessUnits(plan)) {
                parts.add(new FuzzPackets.Part(unit, parts.isEmpty()));
            }
            write(MpegFuzzTest.class, "aac", "valid-usac-tw-lpd-" + length + ".bin", FuzzPackets.audio(0,
                    UsacTestStream.SAMPLING_FREQUENCY, 1, 0, UsacTestStream.audioSpecificConfig(plan), parts));
        }
    }

    /**
     * Encodes a two-tone signal of 0.4 seconds with the libxaac encoder as USAC and writes it as a seed: the
     * encoder's elementary stream holds the {@code AudioSpecificConfig} and then the access units, whose sizes its
     * metadata file lists.
     */
    private static void usacSeed(String encoder, String name, int rate, int channels, String... options)
            throws Exception {
        var directory = java.nio.file.Files.createTempDirectory("smalt-usac-seed");
        var parameters = Path.of(encoder).resolveSibling("impd_drc_config_params.txt");
        if (java.nio.file.Files.exists(parameters)) {
            java.nio.file.Files.copy(parameters, directory.resolve(parameters.getFileName()));
        } else if (List.of(options).contains("-drc:1")) {
            // the encoder codes no DRC, and says nothing, when it cannot open the configuration
            throw new IllegalStateException(name + ": " + parameters + " is missing beside the encoder");
        }
        var frames = (int) (0.4 * rate);
        var wave = new ByteArrayOutputStream();
        var data = new byte[frames * channels * 2];
        for (var i = 0; i < frames; i++) {
            for (var c = 0; c < channels; c++) {
                var value = 0.3 * StrictMath.sin(2 * StrictMath.PI * 440 * (c + 1) * i / rate)
                        + ((i / 2400) % 2 == 1 ? 0.1 * StrictMath.sin(2 * StrictMath.PI * 3100 * i / rate) : 0);
                var sample = (int) (value * 32767);
                data[(i * channels + c) * 2] = (byte) sample;
                data[(i * channels + c) * 2 + 1] = (byte) (sample >> 8);
            }
        }
        var header = java.nio.ByteBuffer.allocate(44).order(java.nio.ByteOrder.LITTLE_ENDIAN);
        header.put("RIFF".getBytes(java.nio.charset.StandardCharsets.US_ASCII)).putInt(36 + data.length)
                .put("WAVEfmt ".getBytes(java.nio.charset.StandardCharsets.US_ASCII)).putInt(16).putShort((short) 1)
                .putShort((short) channels).putInt(rate).putInt(rate * channels * 2).putShort((short) (channels * 2))
                .putShort((short) 16).put("data".getBytes(java.nio.charset.StandardCharsets.US_ASCII))
                .putInt(data.length);
        wave.writeBytes(header.array());
        wave.writeBytes(data);
        java.nio.file.Files.write(directory.resolve("in.wav"), wave.toByteArray());
        var command = new ArrayList<>(List.of(encoder, "-ifile:in.wav", "-ofile:out.es", "-aot:42"));
        command.addAll(List.of(options));
        var process = new ProcessBuilder(command).directory(directory.toFile()).redirectErrorStream(true)
                .redirectOutput(directory.resolve("encoder.log").toFile()).start();
        if (process.waitFor() != 0) {
            throw new IllegalStateException(name + ": the encoder failed with status " + process.exitValue() + ":\n"
                    + java.nio.file.Files.readString(directory.resolve("encoder.log"),
                    java.nio.charset.StandardCharsets.ISO_8859_1));
        }
        var stream = java.nio.file.Files.readAllBytes(directory.resolve("out.es"));
        var position = 0;
        byte[] config = null;
        var parts = new ArrayList<FuzzPackets.Part>();
        for (var line : java.nio.file.Files.readAllLines(directory.resolve("out.txt"))) {
            if (line.startsWith("-dec_info_init:")) {
                var size = Integer.parseInt(line.substring(15).trim());
                config = Arrays.copyOfRange(stream, 0, size);
                position = size;
            } else if (line.startsWith("-ia_mp4_stsz_size:")) {
                var size = Integer.parseInt(line.substring(18).trim());
                parts.add(new FuzzPackets.Part(Arrays.copyOfRange(stream, position, position + size), true));
                position += size;
            }
        }
        if (config == null || parts.isEmpty() || position != stream.length) {
            throw new IllegalStateException(name + ": the encoder's metadata does not describe its stream");
        }
        write(MpegFuzzTest.class, "aac", name, FuzzPackets.audio(0, rate, channels, 0, config, parts));
    }

    /**
     * Writes the bits of an array.
     */
    private static void writeBytes(MsbBitWriter writer, byte[] bytes) {
        for (var b : bytes) {
            writer.write(b & 0xFF, 8);
        }
    }

    @Test
    @DisplayName("writes the seeds of the HEIC target that the HEIC encoder makes")
    void heicEncoder() throws IOException, MediaException.Unsupported, MediaException.LimitExceeded,
            MediaException.CapacityExceeded, InterruptedException {
        var options = HeicEncoderOptions.ofQuality(30).toBuilder().speed(HevcEncoderSpeed.FASTEST).threads(1);
        write(MpegFuzzTest.class, "heic", "valid-encoder-grid-alpha.heic",
                HeicEncoder.encode(gradient(100, 30, 0, true), options.gridTileSize(64).build()));
        var sink = MediaSink.memory();
        try (var writer = HeicEncoder.openAnimationWriter(33, 19, options.automaticGridTileSize().build(), sink)) {
            for (var frame = 0; frame < 4; frame++) {
                writer.write(gradient(33, 19, frame, frame > 0), 40_000);
            }
            writer.finish();
        }
        write(MpegFuzzTest.class, "heic", "valid-encoder-sequence.heic", sink.toByteArray());
    }

    @Test
    @DisplayName("writes the seeds of the HEIC target for the encoder's formats, AVC, thumbnails, depth and gain maps")
    void heicEncoderExtensions() throws IOException, MediaException.Unsupported, MediaException.LimitExceeded,
            MediaException.CapacityExceeded {
        var options = HeicEncoderOptions.ofQuality(30).toBuilder().speed(HevcEncoderSpeed.FASTEST).threads(1);
        write(MpegFuzzTest.class, "heic", "valid-encoder-avc-thumbnail.heic", HeicEncoder.encode(
                gradient(40, 24, 0, true), options.codec(HeicCodec.AVC).thumbnails(16).build()));
        write(MpegFuzzTest.class, "heic", "valid-encoder-12bit-422.heic", HeicEncoder.encode(
                gradient(33, 19, 1, false), options.codec(HeicCodec.HEVC).thumbnails().bitDepth(12)
                        .chromaFormat(ChromaFormat.YUV422).build()));
        var depth = ImageOps.toYuv(gradient(20, 12, 2, false), ChromaFormat.MONOCHROME, ColorInfo.JPEG);
        write(MpegFuzzTest.class, "heic", "valid-encoder-depth.heic", HeicEncoder.encode(gradient(40, 24, 0, false),
                List.of(HeicAuxiliaryPicture.depth(depth)), options.automaticBitDepth().automaticChromaFormat()
                        .build()));
        var gainMap = new GainMap(GainMapMetadata.of(0, 2, GainMapChannel.of(0, 2)), depth);
        var gainMapped = HeicEncoder.encode(gradient(40, 24, 0, false), gainMap, options.build(), options.build());
        write(MpegFuzzTest.class, "heic", "valid-encoder-gain-map.heic", gainMapped);
        FuzzSeeds.write(MpegFuzzTest.class, "heicGainMap", "valid-encoder-tmap.heic", gainMapped);
    }

    @Test
    @DisplayName("writes the HEIC seed of a sequence whose alpha track is timed unlike its color track")
    void heicSequenceAlpha() throws IOException, MediaException, InterruptedException {
        var color = ffmpeg("mp4", video(32, 32, 6), "-c:v", "libx265", "-preset", "ultrafast", "-x265-params",
                "keyint=3:min-keyint=3:bframes=0:scenecut=0:log-level=error", "-tag:v", "hvc1");
        var alpha = ffmpeg("mp4", List.of("-f", "lavfi", "-i",
                        "nullsrc=size=32x32:rate=10:duration=0.6,geq=lum='40+N*30':cb=128:cr=128,format=gray"),
                "-pix_fmt", "gray", "-c:v", "libx265", "-preset", "ultrafast", "-x265-params",
                "keyint=2:min-keyint=2:bframes=0:scenecut=0:log-level=error", "-tag:v", "hvc1");
        var builder = new com.github.auties00.smalt.testkit.HeifSequenceBuilder("msf1", 1000, "msf1", "iso8", "mif1");
        var colorTrack = sequenceTrack(builder, color, 100);
        var alphaTrack = sequenceTrack(builder, alpha, 35,
                com.github.auties00.smalt.testkit.HeifSequenceBuilder.auxi("urn:mpeg:mpegB:cicp:systems:auxiliary:alpha"));
        builder.reference("auxl", alphaTrack, colorTrack);
        write(MpegFuzzTest.class, "heic", "valid-sequence-alpha-timing.heic", builder.build());
    }

    /** Adds the HEVC track of an MP4 file to a sequence, with its sync samples and a duration of its own per sample. */
    private static int sequenceTrack(com.github.auties00.smalt.testkit.HeifSequenceBuilder builder, Path mp4, int delta,
                                     byte[]... entryChildren) throws IOException, MediaException, InterruptedException {
        try (var source = MediaSource.of(mp4); var demuxer = Containers.openDemuxer(source)) {
            var track = (VideoTrack) demuxer.tracks().getFirst();
            var samples = new ArrayList<byte[]>();
            var sync = new ArrayList<Integer>();
            for (var packet = demuxer.read(); packet != null; packet = demuxer.read()) {
                if (packet.keyframe()) {
                    sync.add(samples.size());
                }
                samples.add(packet.data());
            }
            var children = new ArrayList<byte[]>();
            children.add(HeifBuilder.box("hvcC", track.codecConfig().orElseThrow()));
            children.addAll(List.of(entryChildren));
            var id = builder.track("hvc1", track.width(), track.height(), delta, samples, children.toArray(byte[][]::new));
            builder.syncSamples(id, sync.stream().mapToInt(Integer::intValue).toArray());
            return id;
        }
    }

    /** Returns a picture of gradients that moves with {@code frame}, more transparent to the left when asked. */
    private static RgbaPicture gradient(int width, int height, int frame, boolean transparent) {
        var pixels = new byte[width * height * 4];
        for (var y = 0; y < height; y++) {
            for (var x = 0; x < width; x++) {
                var i = (y * width + x) * 4;
                pixels[i] = (byte) (x * 255 / width);
                pixels[i + 1] = (byte) (y * 255 / height);
                pixels[i + 2] = (byte) (frame * 60);
                pixels[i + 3] = (byte) (transparent ? x * 255 / width : 255);
            }
        }
        return RgbaPicture.of(width, height, width * 4, pixels, true);
    }

    @Test
    @DisplayName("writes the seeds of the HEIC target")
    void heic() throws IOException, MediaException, InterruptedException {
        write(MpegFuzzTest.class, "heic", "valid-still.heic", still(ffmpeg("mp4", video(64, 64, 1), "-frames:v",
                "1", "-c:v", "libx265", "-preset", "ultrafast", "-x265-params", "log-level=0")));
        write(MpegFuzzTest.class, "heic", "valid-10bit.heic", still(ffmpeg("mp4", video(32, 32, 1), "-frames:v",
                "1", "-c:v", "libx265", "-preset", "ultrafast", "-pix_fmt", "yuv420p10le", "-x265-params",
                "log-level=0")));
        write(MpegFuzzTest.class, "heic", "valid-avc.heic", avcStill(ffmpeg("mp4", video(32, 32, 1), "-frames:v",
                "1", "-c:v", "libx264", "-preset", "ultrafast", "-profile:v", "baseline")));
        write(MpegFuzzTest.class, "heic", "valid-collection.heic", collection(ffmpeg("mp4", video(32, 32, 1),
                "-frames:v", "1", "-c:v", "libx265", "-preset", "ultrafast", "-x265-params", "log-level=0")));
        var random = new java.util.Random(7);
        var rgb = new byte[8 * 8 * 3];
        random.nextBytes(rgb);
        write(MpegFuzzTest.class, "heic", "valid-unci-rgb3.heic", unci(rgb, 8, 8,
                HeifBuilder.fullBox("uncC", 1, 0, new byte[]{'r', 'g', 'b', '3'})));
        var v210 = com.github.auties00.smalt.testkit.Oracle.run(com.github.auties00.smalt.testkit.Oracle.Tool.FFMPEG,
                java.time.Duration.ofMinutes(1), List.of("-v", "error", "-f", "lavfi", "-i",
                        "testsrc2=size=48x4:rate=1", "-frames:v", "1", "-pix_fmt", "yuv422p10le", "-c:v", "v210", "-f",
                        "rawvideo", "-"));
        // multi-Y 4:2:2 (Cb Y Cr Y) of 10-bit values in reversed little-endian blocks of 4 bytes, rows of 128 bytes
        write(MpegFuzzTest.class, "heic", "valid-unci-v210.heic", unci(v210, 48, 4,
                uncC(new int[]{1, 0, 2, 0}, 10, 1, 5, 4, 0x30, 128), cmpd(1, 2, 3)));
        var gray = new byte[16 * 8];
        for (var i = 0; i < gray.length; i++) {
            gray[i] = (byte) ((i % 16) * 7 + (i / 16) * 3);
        }
        var deflater = new java.util.zip.Deflater(9);
        deflater.setInput(gray);
        deflater.finish();
        var compressed = new byte[1024];
        var size = deflater.deflate(compressed);
        deflater.end();
        write(MpegFuzzTest.class, "heic", "valid-unci-zlib.heic", unci(Arrays.copyOf(compressed, size), 16, 8,
                uncC(new int[]{0}, 8, 0, 0, 0, 0, 0), cmpd(0),
                HeifBuilder.fullBox("cmpC", 0, 0, new byte[]{'z', 'l', 'i', 'b', 0})));
    }

    @Test
    @DisplayName("writes the seeds of the HEIC target for the uncompressed items of ISO/IEC 23001-17 extensions")
    void heicUncompressed() throws IOException {
        for (var seed : UnciSeeds.values()) {
            write(MpegFuzzTest.class, "heic", seed.fileName(), seed.file());
        }
    }

    /**
     * Builds a collection around one HEVC picture: three master images, a hidden one and an alternatives group, a
     * stereo pair and a burst, for the page reader.
     */
    private static byte[] collection(Path mp4) throws IOException, MediaException, InterruptedException {
        try (var source = MediaSource.of(mp4); var demuxer = Containers.openDemuxer(source)) {
            var track = (VideoTrack) demuxer.tracks().getFirst();
            var data = demuxer.read().data();
            var builder = new HeifBuilder().brands("mif1", "mif1", "heic", "miaf");
            var ids = new int[6];
            for (var i = 0; i < ids.length; i++) {
                ids[i] = builder.item("hvc1", data, HeifBuilder.plain(HeifBuilder.ispe(track.width(), track.height())),
                        HeifBuilder.essential(HeifBuilder.box("hvcC", track.codecConfig().orElseThrow())));
            }
            builder.hidden(ids[3]);
            builder.metaBox(HeifBuilder.grpl(HeifBuilder.entityGroup("altr", 100, ids[4], ids[5]),
                    HeifBuilder.entityGroup("ster", 101, ids[1], ids[2]),
                    HeifBuilder.entityGroup("brst", 102, ids[0], ids[1], ids[2])));
            return builder.primary(ids[0]).build();
        }
    }

    private static byte[] avcStill(Path mp4) throws IOException, MediaException, InterruptedException {
        try (var source = MediaSource.of(mp4); var demuxer = Containers.openDemuxer(source)) {
            var track = (VideoTrack) demuxer.tracks().getFirst();
            var packet = demuxer.read();
            var builder = new HeifBuilder().brands("avci", "avci", "mif1", "miaf");
            var id = builder.item("avc1", packet.data(),
                    HeifBuilder.plain(HeifBuilder.ispe(track.width(), track.height())),
                    HeifBuilder.essential(HeifBuilder.box("avcC", track.codecConfig().orElseThrow())));
            return builder.primary(id).build();
        }
    }

    private static byte[] unci(byte[] data, int width, int height, byte[]... properties) {
        var builder = new HeifBuilder().brands("mif1", "mif1", "miaf");
        var all = new HeifBuilder.Property[properties.length + 1];
        all[0] = HeifBuilder.plain(HeifBuilder.ispe(width, height));
        for (var i = 0; i < properties.length; i++) {
            all[i + 1] = HeifBuilder.essential(properties[i]);
        }
        return builder.primary(builder.item("unci", data, all)).build();
    }

    private static byte[] uncC(int[] indexes, int depth, int sampling, int interleave, int blockSize, int flags,
                               int rowAlign) {
        var out = new ByteArrayOutputStream();
        HeifBuilder.u32(out, 0);
        HeifBuilder.u32(out, indexes.length);
        for (var index : indexes) {
            HeifBuilder.u16(out, index);
            out.write(depth - 1);
            out.write(0);
            out.write(0);
        }
        out.write(sampling);
        out.write(interleave);
        out.write(blockSize);
        out.write(flags);
        HeifBuilder.u32(out, 0);
        HeifBuilder.u32(out, rowAlign);
        HeifBuilder.u32(out, 0);
        HeifBuilder.u32(out, 0);
        HeifBuilder.u32(out, 0);
        return HeifBuilder.fullBox("uncC", 0, 0, out.toByteArray());
    }

    private static byte[] cmpd(int... types) {
        var out = new ByteArrayOutputStream();
        HeifBuilder.u32(out, types.length);
        for (var type : types) {
            HeifBuilder.u16(out, type);
        }
        return HeifBuilder.box("cmpd", out.toByteArray());
    }

    @Test
    @DisplayName("writes the seeds of the H.264 parameter set target")
    void streams() throws IOException, MediaException, InterruptedException {
        var mp4 = ffmpeg("mp4", video(48, 32, 1), "-c:v", "libx264", "-preset", "ultrafast", "-vf", "crop=46:30");
        write(MpegFuzzTest.class, "h264Info", "valid-avcc-cropped.bin", firstTrack(mp4).codecConfig().orElseThrow());
        var interlaced = ffmpeg("mp4", video(32, 64, 2), "-c:v", "libx264", "-preset", "ultrafast",
                "-pix_fmt", "yuv422p10le", "-flags", "+ildct+ilme", "-x264-params", "tff=1");
        write(MpegFuzzTest.class, "h264Info", "valid-avcc-high422-interlaced.bin",
                firstTrack(interlaced).codecConfig().orElseThrow());
        var annexB = ffmpeg("h264", video(32, 32, 1), "-c:v", "libx264", "-preset", "ultrafast", "-r", "25");
        write(MpegFuzzTest.class, "h264Info", "valid-annexb.bin", Fixtures.read(annexB));
        var config = firstTrack(mp4).codecConfig().orElseThrow();
        // avcC: 5 header bytes, the SPS count byte, a 16-bit length, then the first SPS NAL unit
        var spsLength = (config[6] & 0xFF) << 8 | config[7] & 0xFF;
        write(MpegFuzzTest.class, "h264Info", "valid-sps.bin", Arrays.copyOfRange(config, 8, 8 + spsLength));
        var lossless = ffmpeg("mp4", video(32, 32, 1), "-c:v", "libx264", "-preset", "ultrafast",
                "-pix_fmt", "yuv444p", "-qp", "0");
        write(MpegFuzzTest.class, "h264Info", "valid-avcc-high444-lossless.bin",
                firstTrack(lossless).codecConfig().orElseThrow());
        var planes = Fixtures.read(separatePlanes());
        // the stream starts with a 4-byte start code and the SPS, which the zero bytes of the next start code end
        var end = 4;
        while (planes[end] != 0 || planes[end + 1] != 0 || planes[end + 2] != 1) {
            end++;
        }
        while (planes[end - 1] == 0) {
            end--;
        }
        write(MpegFuzzTest.class, "h264Info", "valid-sps-separate-planes.bin", Arrays.copyOfRange(planes, 4, end));
    }

    /**
     * Splits the first access units of the separate-color-plane test stream, whose pictures are written as the
     * slices of the Y, Cb and Cr planes in turn, into Annex B packets.
     *
     * @param count the number of access units
     * @return the packets, the first holding the parameter sets
     */
    private static List<FuzzPackets.Part> separatePlaneUnits(int count) throws IOException {
        var data = Fixtures.read(separatePlanes());
        var starts = new ArrayList<Integer>();
        for (var i = 0; i + 3 <= data.length; i++) {
            if (data[i] == 0 && data[i + 1] == 0 && data[i + 2] == 1) {
                starts.add(i + 3);
            }
        }
        var parts = new ArrayList<FuzzPackets.Part>();
        var unit = new ByteArrayOutputStream();
        var started = false;
        var idr = false;
        var planeStarts = 0;
        for (var n = 0; n < starts.size() && parts.size() < count; n++) {
            var from = starts.get(n);
            var to = n + 1 < starts.size() ? starts.get(n + 1) - 3 : data.length;
            while (to > from && data[to - 1] == 0) {
                to--;
            }
            var type = data[from] & 0x1F;
            // a slice whose first_mb_in_slice is 0 starts a plane, and every third plane starts a picture
            if ((type == 1 || type == 5) && (data[from + 1] & 0x80) != 0 && planeStarts++ % 3 == 0 && started) {
                parts.add(new FuzzPackets.Part(unit.toByteArray(), idr));
                unit.reset();
                idr = false;
            }
            started |= type == 1 || type == 5;
            idr |= type == 5;
            unit.writeBytes(new byte[]{0, 0, 0, 1});
            unit.write(data, from, to - from);
        }
        return parts;
    }

    @Test
    @DisplayName("writes the H.264 seeds of the Extended profile tools from the JM test streams")
    void extended() throws IOException {
        extendedSeed("dp-slices", "valid-extended-partitions.bin", 3, 176, 144);
        extendedSeed("sp-switch", "valid-extended-switching-sp.bin", 4, 176, 144);
        extendedSeed("si-model", "valid-extended-si.bin", 2, 32, 32);
    }

    /**
     * Writes the first access units of a stream of the H.264 Extended profile test as a seed: slice data
     * partitions, switching SP slices and SI macroblocks.
     */
    private static void extendedSeed(String stream, String name, int units, int width, int height) throws IOException {
        try {
            var file = Path.of(FuzzSeedWriter.class.getResource(
                    "/com/github/auties00/smalt/video/h264/extended/" + stream + ".264").toURI());
            write(MpegFuzzTest.class, "h264", name, FuzzPackets.video(0, width, height, null,
                    h264AccessUnits(Fixtures.read(file)).subList(0, units)));
        } catch (URISyntaxException exception) {
            throw new IllegalStateException(exception);
        }
    }

    private static byte[] resource(String path) throws IOException {
        try {
            return Fixtures.read(Path.of(FuzzSeedWriter.class.getResource(path).toURI()));
        } catch (URISyntaxException exception) {
            throw new IllegalStateException(exception);
        }
    }

    private static Path separatePlanes() {
        try {
            return Path.of(FuzzSeedWriter.class.getResource(
                    "/com/github/auties00/smalt/video/h264/chroma444/m8-cabac-slices-sep.264").toURI());
        } catch (URISyntaxException exception) {
            throw new IllegalStateException(exception);
        }
    }

    private static VideoTrack firstTrack(Path file) throws IOException, MediaException, InterruptedException {
        try (var source = MediaSource.of(file); var demuxer = Containers.openDemuxer(source)) {
            return (VideoTrack) demuxer.tracks().getFirst();
        }
    }

    private static byte[] still(Path mp4) throws IOException, MediaException, InterruptedException {
        try (var source = MediaSource.of(mp4); var demuxer = Containers.openDemuxer(source)) {
            var track = (VideoTrack) demuxer.tracks().getFirst();
            var packet = demuxer.read();
            var builder = new HeifBuilder().brands("heic", "heic", "mif1");
            var id = builder.item("hvc1", packet.data(),
                    HeifBuilder.plain(HeifBuilder.ispe(track.width(), track.height())),
                    HeifBuilder.essential(HeifBuilder.box("hvcC", track.codecConfig().orElseThrow())));
            return builder.primary(id).build();
        }
    }

    @Test
    @DisplayName("writes the HEVC seeds of field coding and of a start at a recovery point")
    void hevcRandomAccess() throws IOException {
        var vectors = Path.of("src", "test", "resources", "com", "github", "auties00", "smalt", "video", "hevc",
                "random");
        var fields = Fixtures.read(vectors.resolve("field-ld-bff-10.hevc"));
        write(MpegFuzzTest.class, "hevc", "valid-field-annexb.bin",
                FuzzPackets.video(1, 128, 128, null, accessUnits(fields, 6)));
        // the low delay stream cut at its second recovery point, its parameter sets kept
        var recovery = Fixtures.read(vectors.resolve("rp-ld.hevc"));
        var starts = nalStarts(recovery);
        var parameterSets = 0;
        while (nalType(recovery, starts.get(parameterSets)) >= 32
                && nalType(recovery, starts.get(parameterSets)) <= 34) {
            parameterSets++;
        }
        var recoveryPoints = 0;
        var cut = -1;
        for (var start : starts) {
            if (nalType(recovery, start) == 39 && (recovery[payloadOffset(recovery, start)] & 0xFF) == 6
                    && ++recoveryPoints == 2) {
                cut = start;
                break;
            }
        }
        var stream = new byte[starts.get(parameterSets) + recovery.length - cut];
        System.arraycopy(recovery, 0, stream, 0, starts.get(parameterSets));
        System.arraycopy(recovery, cut, stream, starts.get(parameterSets), recovery.length - cut);
        write(MpegFuzzTest.class, "hevc", "valid-recovery-cut-annexb.bin",
                FuzzPackets.video(0, 128, 96, null, accessUnits(stream, 6)));
    }

    @Test
    @DisplayName("writes the seeds of the layered H.264 target from the scalable, alpha and 3D-AVC test streams")
    void h264Layers() throws IOException {
        var vectors = Path.of("src", "test", "resources", "com", "github", "auties00", "smalt", "video", "h264");
        for (var name : List.of("svc-cgs-temporal", "svc-mgs-keys", "svc-spatial")) {
            write(MpegFuzzTest.class, "h264Layers", "valid-" + name + ".bin", FuzzPackets.video(0, 0, 0, null,
                    nalUnitParts(Fixtures.read(vectors.resolve("svc").resolve(name + ".264")))));
        }
        write(MpegFuzzTest.class, "h264Layers", "valid-aux9-cabac-slices.bin", FuzzPackets.video(0, 0, 0, null,
                nalUnitParts(Fixtures.read(vectors.resolve("auxiliary").resolve("aux9-cabac-slices.264")))));
        // 3D-AVC streams of the 3DV-ATM encoder, whole in one packet, decoded with their depth views (options bit 1)
        write(MpegFuzzTest.class, "h264Layers", "valid-3davc-tools.bin", FuzzPackets.video(2, 128, 96, null,
                List.of(new FuzzPackets.Part(Fixtures.read(vectors.resolve("avc3d")
                        .resolve("atm-tools-texture-first.264")), true))));
        write(MpegFuzzTest.class, "h264Layers", "valid-3davc-depth-range-weights.bin", FuzzPackets.video(2, 128, 96,
                null, List.of(new FuzzPackets.Part(Fixtures.read(vectors.resolve("avc3d").resolve("atm-drwp-b.264")),
                        true))));
        write(MpegFuzzTest.class, "h264Layers", "valid-3davc-cavlc-tools.bin", FuzzPackets.video(2, 128, 96, null,
                List.of(new FuzzPackets.Part(Fixtures.read(vectors.resolve("avc3d")
                        .resolve("atm-cavlc-tools-texture-first.264")), true))));
        write(MpegFuzzTest.class, "h264Layers", "valid-3davc-monochrome.bin", FuzzPackets.video(2, 128, 96, null,
                List.of(new FuzzPackets.Part(Fixtures.read(vectors.resolve("avc3d").resolve("atm-tools-monochrome.264")),
                        true))));
    }

    /**
     * Returns one part per NAL unit of an Annex B stream, its start code included; only the first is flagged as a
     * keyframe.
     */
    private static List<FuzzPackets.Part> nalUnitParts(byte[] stream) {
        var starts = nalStarts(stream);
        var parts = new ArrayList<FuzzPackets.Part>();
        for (var index = 0; index < starts.size(); index++) {
            var end = index + 1 < starts.size() ? starts.get(index + 1) : stream.length;
            parts.add(new FuzzPackets.Part(Arrays.copyOfRange(stream, starts.get(index), end), index == 0));
        }
        return parts;
    }

    @Test
    @DisplayName("writes the HEVC seeds of screen content coding and of separate color planes")
    void hevcSccAndPlanes() throws IOException {
        var vectors = Path.of("src", "test", "resources", "com", "github", "auties00", "smalt", "video", "hevc");
        write(MpegFuzzTest.class, "hevc", "valid-scc-annexb.bin", FuzzPackets.video(0, 192, 128, null,
                accessUnits(Fixtures.read(vectors.resolve("scc").resolve("scc-ld-444-8.hevc")), 6)));
        write(MpegFuzzTest.class, "hevc", "valid-scc-lossless-annexb.bin", FuzzPackets.video(0, 192, 128, null,
                accessUnits(Fixtures.read(vectors.resolve("scc").resolve("scc-ld-444-8-lossless.hevc")), 3)));
        write(MpegFuzzTest.class, "hevc", "valid-scc-422-annexb.bin", FuzzPackets.video(0, 192, 128, null,
                accessUnits(Fixtures.read(vectors.resolve("scc").resolve("scc-ld-422-10.hevc")), 3)));
        // the first slice segment of every plane starts a part, so 18 parts hold six pictures
        write(MpegFuzzTest.class, "hevc", "valid-separate-planes-annexb.bin", FuzzPackets.video(1, 128, 96, null,
                accessUnits(Fixtures.read(vectors.resolve("planes").resolve("planes-ra-10.bit")), 18)));
    }

    @Test
    @DisplayName("writes the seeds of the multi-layer HEVC target (scalable, multiview, alpha and 3D) and a layered HEIC image")
    void hevcLayers() throws IOException {
        var vectors = Path.of("src", "test", "resources", "com", "github", "auties00", "smalt", "video", "hevc",
                "multilayer");
        // the options select an output layer set in bits 1 to 3 (7 for the last one); bit 0 asks for high bit depth
        write(MpegFuzzTest.class, "hevcLayers", "valid-shvc-2x.bin", FuzzPackets.video(2, 128, 96, null,
                accessUnits(Fixtures.read(vectors.resolve("shvc-2x-ld.hevc")), 8)));
        write(MpegFuzzTest.class, "hevcLayers", "valid-shvc-1.5x-ra.bin", FuzzPackets.video(14, 96, 72, null,
                accessUnits(Fixtures.read(vectors.resolve("shvc-1.5x-ra.hevc")), 10)));
        write(MpegFuzzTest.class, "hevcLayers", "valid-shvc-snr-8-10.bin", FuzzPackets.video(3, 128, 96, null,
                accessUnits(Fixtures.read(vectors.resolve("shvc-snr-8-10.hevc")), 6)));
        write(MpegFuzzTest.class, "hevcLayers", "valid-mvhevc.bin", FuzzPackets.video(2, 128, 96, null,
                accessUnits(Fixtures.read(vectors.resolve("mvhevc-ld.hevc")), 6)));
        // output layer set 0 with the alpha layer attached to the primary pictures
        write(MpegFuzzTest.class, "hevcLayers", "valid-alpha.bin", FuzzPackets.video(0, 128, 96, null,
                accessUnits(Fixtures.read(vectors.resolve("alpha-ld.hevc")), 6)));
        // the last output layer set: two texture views with inter-view motion and residual prediction and
        // illumination compensation, and their depth views; each picture of each layer is one part
        write(MpegFuzzTest.class, "hevcLayers", "valid-3dhevc.bin", FuzzPackets.video(14, 128, 128, null,
                accessUnits(Fixtures.read(vectors.resolveSibling("threeD").resolve("tex-all.hevc")), 12)));
        // the same views with every texture and depth tool: depth intra modes, DC coding, the texture merging
        // candidate, view synthesis prediction and depth-based block partitioning
        write(MpegFuzzTest.class, "hevcLayers", "valid-3dhevc-depth.bin", FuzzPackets.video(14, 128, 128, null,
                accessUnits(Fixtures.read(vectors.resolveSibling("threeD").resolve("depth-all.hevc")), 16)));
        var unit = HevcAccessUnit.first(Fixtures.read(vectors.resolve("shvc-2x-ld.hevc")));
        var builder = new HeifBuilder().brands("heic", "heic", "mif1");
        var base = builder.item("hvc1", HevcAccessUnit.lengthPrefixed(unit.slices(layer -> layer == 0)),
                HeifBuilder.plain(HeifBuilder.ispe(64, 48)),
                HeifBuilder.essential(HeifBuilder.box("hvcC", unit.hvcC())));
        var layered = builder.item("lhv1", HevcAccessUnit.lengthPrefixed(unit.slices(layer -> true)),
                HeifBuilder.plain(HeifBuilder.ispe(128, 96)),
                HeifBuilder.essential(HeifBuilder.box("lhvC", unit.lhvC())),
                HeifBuilder.essential(HeifBuilder.fullBox("tols", 0, 0, new byte[]{0, 1})));
        builder.metaBox(HeifBuilder.grpl(HeifBuilder.entityGroup("altr", 100, layered, base))).primary(base);
        write(MpegFuzzTest.class, "heic", "valid-lhv1.heic", builder.build());
    }

    /**
     * Splits an Annex B HEVC stream into its first access units, each from the start code (with its leading zero
     * byte) of its first NAL unit; a new access unit starts at a parameter set, prefix SEI or access unit delimiter
     * or a first slice segment once the current one holds a slice. Only the first is flagged as a keyframe.
     */
    private static List<FuzzPackets.Part> accessUnits(byte[] stream, int limit) {
        var starts = nalStarts(stream);
        var boundaries = new ArrayList<Integer>();
        var slice = false;
        for (var start : starts) {
            var type = nalType(stream, start);
            var vcl = type < 32;
            var first = vcl && (stream[payloadOffset(stream, start)] & 0x80) != 0;
            if (boundaries.isEmpty() || slice && (first || type >= 32 && type <= 39)) {
                boundaries.add(start);
                slice = false;
            }
            slice |= vcl;
        }
        boundaries.add(stream.length);
        var parts = new ArrayList<FuzzPackets.Part>();
        for (var index = 0; index + 1 < boundaries.size() && parts.size() < limit; index++) {
            parts.add(new FuzzPackets.Part(Arrays.copyOfRange(stream, boundaries.get(index), boundaries.get(index + 1)),
                    index == 0));
        }
        return parts;
    }

    /**
     * Returns the index of the start code of every NAL unit, at its leading zero byte for a four-byte start code.
     */
    private static List<Integer> nalStarts(byte[] stream) {
        var starts = new ArrayList<Integer>();
        for (var index = 0; index + 2 < stream.length; index++) {
            if (stream[index] == 0 && stream[index + 1] == 0 && stream[index + 2] == 1) {
                starts.add(index > 0 && stream[index - 1] == 0 ? index - 1 : index);
                index += 2;
            }
        }
        return starts;
    }

    private static int payloadOffset(byte[] stream, int start) {
        return start + (stream[start + 2] == 1 ? 3 : 4) + 2;
    }

    private static int nalType(byte[] stream, int start) {
        return (stream[start + (stream[start + 2] == 1 ? 3 : 4)] >> 1) & 0x3F;
    }

    @Test
    @DisplayName("writes the H.264 and HEVC seeds of the film grain, frame packing and display orientation messages")
    void displaySei() throws IOException {
        var h264 = Fixtures.read(ffmpeg("h264", video(64, 64, 4), "-c:v", "libx264", "-bf", "1", "-x264-params",
                "frame-packing=3:colorprim=bt2020:transfer=bt2020-10:colormatrix=bt2020nc:"
                        + "alternative-transfer=arib-std-b67"));
        var grain = List.of(List.of(new SeiWriter.Interval(0, 255, 60, 8, 6)),
                List.of(new SeiWriter.Interval(0, 127, 40, 6, 6), new SeiWriter.Interval(128, 255, 90, 12, 3)),
                List.<SeiWriter.Interval>of());
        var annotated = SeiWriter.insert(h264, false, false, picture -> List.of(
                SeiWriter.nal(false, 19, SeiWriter.filmGrain(false, 3, picture == 0 ? 1 : 0, grain)),
                SeiWriter.nal(false, 47, SeiWriter.displayOrientation(false, true, false, 16384, 1))));
        write(MpegFuzzTest.class, "h264", "valid-sei-display-grain.bin",
                FuzzPackets.video(0, 64, 64, null, h264AccessUnits(annotated)));
        var hevc = Fixtures.read(ffmpeg("hevc", video(64, 64, 4), "-c:v", "libx265", "-x265-params",
                "log-level=error:bframes=1"));
        var annotatedHevc = SeiWriter.insert(hevc, true, false, picture -> List.of(
                SeiWriter.nal(true, 19, SeiWriter.filmGrain(true, 3, picture == 0 ? 1 : 0, grain)),
                SeiWriter.nal(true, 45, SeiWriter.framePacking(true, 0, 4, false, 1, false, false, false, false,
                        true, true, new int[]{0, 0, 0, 0}, 1, false)),
                SeiWriter.nal(true, 47, SeiWriter.displayOrientation(true, false, true, 32768, 0))));
        write(MpegFuzzTest.class, "hevc", "valid-sei-display-grain.bin",
                FuzzPackets.video(0, 64, 64, null, accessUnits(annotatedHevc, 6)));
    }

    @Test
    @DisplayName("writes the H.264 and HEVC seeds of the HDR10+, active format, bar data, pan-scan, time code and"
            + " Dolby Vision metadata")
    void metadataSei() throws IOException {
        var h264 = Fixtures.read(ffmpeg("h264", video(64, 64, 4), "-c:v", "libx264", "-bf", "1", "-x264-params",
                "pic-struct=1"));
        var annotated = SeiWriter.insert(h264, false, true, picture -> List.of(SeiWriter.nal(false, List.<Object[]>of(
                new Object[]{1, MetadataSeiCases.pictureTiming(0, MetadataSeiCases.Clock.full(4, true, 2, 0, 1,
                        picture))},
                new Object[]{2, MetadataSeiCases.panScan(false, 0, picture == 0, new int[]{16, -16, 8, -8})},
                new Object[]{4, MetadataSeiCases.hdr10Plus(100 + picture, picture % 2 * 2 + 1, picture == 1)},
                new Object[]{4, MetadataSeiCases.afd(picture + 8)},
                new Object[]{4, MetadataSeiCases.bars(10, 50, -1, -1)}))));
        write(MpegFuzzTest.class, "h264", "valid-sei-metadata.bin",
                FuzzPackets.video(0, 64, 64, null, h264AccessUnits(annotated)));
        var hevc = Fixtures.read(ffmpeg("hevc", video(64, 64, 4), "-c:v", "libx265", "-x265-params",
                "log-level=error:bframes=1"));
        var annotatedHevc = SeiWriter.insert(hevc, true, false, picture -> List.of(SeiWriter.nal(true,
                List.<Object[]>of(
                        new Object[]{2, MetadataSeiCases.panScan(true, 0, picture == 0, new int[]{16, -16, 8, -8})},
                        new Object[]{4, MetadataSeiCases.hdr10Plus(100 + picture, picture % 2 * 2 + 1, picture == 1)},
                        new Object[]{4, MetadataSeiCases.afd(picture + 8)},
                        new Object[]{4, MetadataSeiCases.bars(-1, -1, 10, 50)},
                        new Object[]{136, MetadataSeiCases.timeCode(MetadataSeiCases.Clock.full(0, false, picture, 1,
                                2, 3), new MetadataSeiCases.Clock(4, true, 2, 0, -1, -1, false))}))));
        var withRpus = new ByteArrayOutputStream();
        var units = SeiWriter.nalUnits(annotatedHevc);
        for (var index = 0; index < units.size(); index++) {
            withRpus.writeBytes(new byte[]{0, 0, 0, 1});
            withRpus.writeBytes(units.get(index));
            var type = (units.get(index)[0] >> 1) & 0x3F;
            if (type < 32 && (index + 1 == units.size() || SeiWriter.firstSlice(true, units.get(index + 1))
                    || ((units.get(index + 1)[0] >> 1) & 0x3F) >= 32)) {
                withRpus.writeBytes(new byte[]{0, 0, 0, 1});
                withRpus.writeBytes(DolbyVisionRpus.of(DolbyVisionRpus.Kind.PROFILE_8).frame(index).hevcNal());
            }
        }
        write(MpegFuzzTest.class, "hevc", "valid-sei-metadata.bin",
                FuzzPackets.video(0, 64, 64, null, accessUnits(withRpus.toByteArray(), 6)));
    }

    /**
     * Splits an Annex B H.264 stream into its access units, each from the start code of its first NAL unit; a new
     * access unit starts at an SEI, parameter set or access unit delimiter NAL unit, or a first slice or slice data
     * partition A, once the current one holds a slice. Only the first is flagged as a keyframe.
     */
    private static List<FuzzPackets.Part> h264AccessUnits(byte[] stream) {
        var starts = nalStarts(stream);
        var boundaries = new ArrayList<Integer>();
        var slice = false;
        for (var start : starts) {
            var header = start + (stream[start + 2] == 1 ? 3 : 4);
            var type = stream[header] & 0x1F;
            var vcl = type == 1 || type == 2 || type == 5;
            var first = vcl && (stream[header + 1] & 0x80) != 0;
            if (boundaries.isEmpty() || slice && (first || type == 6 || type == 7 || type == 8 || type == 9)) {
                boundaries.add(start);
                slice = false;
            }
            slice |= type >= 1 && type <= 5;
        }
        boundaries.add(stream.length);
        var parts = new ArrayList<FuzzPackets.Part>();
        for (var index = 0; index + 1 < boundaries.size(); index++) {
            parts.add(new FuzzPackets.Part(Arrays.copyOfRange(stream, boundaries.get(index), boundaries.get(index + 1)),
                    index == 0));
        }
        return parts;
    }

    private static void seed(String method, String name, Codec codec, Path file) throws IOException, MediaException,
            InterruptedException {
        write(MpegFuzzTest.class, method, name, FuzzSeeds.packets(file, codec, 0, 6));
    }

    @Test
    @DisplayName("writes the E-AC-3 seeds of Smalt's encoder tools: dependent substreams, pre-noise data, enhanced coupling, metadata")
    void eac3Tools() throws Exception {
        for (var name : com.github.auties00.smalt.audio.ac3.Eac3ToolStreams.NAMES) {
            var parts = new ArrayList<FuzzPackets.Part>();
            var stream = com.github.auties00.smalt.audio.ac3.Eac3ToolStreams.stream(name);
            var position = 0;
            var start = 0;
            // access units: an independent frame of substream 0 with the dependent frames after it
            while (position + 6 <= stream.length && parts.size() < 6) {
                var words = (((stream[position + 2] & 0x07) << 8) | (stream[position + 3] & 0xFF)) + 1;
                var next = position + 2 * words;
                var independent = next + 6 > stream.length || ((stream[next + 2] & 0xFF) >> 6) != 1;
                if (independent) {
                    parts.add(new FuzzPackets.Part(Arrays.copyOfRange(stream, start, next), true));
                    start = next;
                }
                position = next;
            }
            var channels = name.startsWith("surround") ? 12 : 2;
            write(MpegFuzzTest.class, "eac3", "valid-" + name + ".bin",
                    FuzzPackets.audio(0, 48000, channels, 0, null, parts));
        }
    }

    @Test
    @DisplayName("writes the seeds of the HEIC gain map target: an iPhone-style portrait with an Apple gain map")
    void gainMaps() throws IOException {
        var portrait = com.github.auties00.smalt.image.heic.HeicGainMapTest.portrait(32, 24,
                com.github.auties00.smalt.image.heic.HeicGainMapTest.exif(1, 2, 3, 100));
        com.github.auties00.smalt.testkit.fuzz.FuzzSeeds.write(MpegFuzzTest.class, "heicGainMap", "valid-portrait.heic",
                portrait);
    }
}
