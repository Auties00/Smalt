package com.github.auties00.smalt.video.fuzz;

import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.testkit.Codecs;
import com.github.auties00.smalt.testkit.Fixtures;
import com.github.auties00.smalt.testkit.fuzz.FuzzPackets;
import com.github.auties00.smalt.testkit.fuzz.FuzzSeeds;
import com.github.auties00.smalt.track.Codec;
import com.github.auties00.smalt.track.Packet;
import com.github.auties00.smalt.track.Rational;
import com.github.auties00.smalt.video.FrameSideData;
import com.github.auties00.smalt.video.VideoFrame;
import com.github.auties00.smalt.video.av1.Av1Encoder;
import com.github.auties00.smalt.video.av1.Av1EncoderOptions;
import com.github.auties00.smalt.video.av1.Av1FilmGrain;
import com.github.auties00.smalt.video.av1.Av1FilmGrainTable;
import com.github.auties00.smalt.video.av1.internal.encoder.MetadataObus;
import com.github.auties00.smalt.video.vp9.internal.Vp9TestVideo;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static com.github.auties00.smalt.testkit.fuzz.FuzzSeeds.args;
import static com.github.auties00.smalt.testkit.fuzz.FuzzSeeds.copy;
import static com.github.auties00.smalt.testkit.fuzz.FuzzSeeds.ffmpeg;
import static com.github.auties00.smalt.testkit.fuzz.FuzzSeeds.video;
import static com.github.auties00.smalt.testkit.fuzz.FuzzSeeds.write;

/**
 * Writes the committed seeds of the video fuzz targets (tools/fuzz/README.md): a few frames encoded by ffmpeg and
 * converted to the packet format through Smalt's demuxers, still AVIF images, and the seeds of the AV1 Annex B and
 * tile list targets, the temporal units of the streams of the AV1 tests. Runs only with
 * {@code -Dsmalt.fuzz.writeSeeds=true}. The AVIF seeds of derived images and sample transforms,
 * {@code valid-derived.avif} and {@code valid-sato.avif}, are written with the behavior samples by
 * {@code tools/testdata/behavior/make-avif-samples.py}.
 */
@EnabledIfSystemProperty(named = "smalt.fuzz.writeSeeds", matches = "true",
        disabledReason = "[opt-in:fuzz-seeds] runs only with -Dsmalt.fuzz.writeSeeds=true")
class FuzzSeedWriter {
    /**
     * Rewrites every brand of the leading {@code ftyp} box of a file as {@code mif1}, the generic HEIF brand, so that
     * only the coding of its items tells it is AVIF.
     */
    private static byte[] genericBrands(byte[] data) {
        var copy = data.clone();
        var size = ((copy[0] & 0xFF) << 24) | ((copy[1] & 0xFF) << 16) | ((copy[2] & 0xFF) << 8) | (copy[3] & 0xFF);
        for (var offset = 8; offset + 4 <= size; offset += 4) {
            if (offset != 12) {
                System.arraycopy(new byte[]{'m', 'i', 'f', '1'}, 0, copy, offset, 4);
            }
        }
        return copy;
    }

    @Test
    @DisplayName("writes the seeds of the video decoder targets")
    void seeds() throws IOException, MediaException, InterruptedException {
        seed("vp9", "valid-profile0.bin", Codec.VP9, 0, ffmpeg("ivf", video(32, 32, 3), "-c:v", "libvpx-vp9",
                "-deadline", "realtime", "-b:v", "50k"));
        seed("vp9", "valid-profile2-10bit.bin", Codec.VP9, 1, ffmpeg("ivf", video(32, 32, 2), "-c:v", "libvpx-vp9",
                "-deadline", "realtime", "-b:v", "50k", "-pix_fmt", "yuv420p10le"));
        seed("vp9", "valid-profile1-444-tiles.bin", Codec.VP9, 0, ffmpeg("ivf", video(320, 16, 2), "-c:v",
                "libvpx-vp9", "-deadline", "realtime", "-b:v", "50k", "-pix_fmt", "yuv444p", "-tile-columns", "1"));
        // the transparent behavior sample of core, made by tools/testdata/behavior/make-samples.sh
        write(VideoFuzzTest.class, "vp9Alpha", "valid-webm-alpha.bin", FuzzSeeds.alphaPackets(Path.of("..", "core",
                "src", "test", "resources", "samples", "matroska", "vp9-alpha.webm"), 4));
        seed("av1", "valid-8bit.bin", Codec.AV1, 0, ffmpeg("ivf", video(32, 32, 3), "-c:v", "libaom-av1",
                "-cpu-used", "8", "-b:v", "50k"));
        seed("av1", "valid-10bit-444.bin", Codec.AV1, 1, ffmpeg("ivf", video(32, 32, 2), "-c:v", "libaom-av1",
                "-cpu-used", "8", "-b:v", "50k", "-pix_fmt", "yuv444p10le"));
        seed("av1", "valid-mp4.bin", Codec.AV1, 0, ffmpeg("mp4", video(32, 32, 2), "-c:v", "libaom-av1",
                "-cpu-used", "8", "-b:v", "50k", "-enable-cdef", "0"));
        var still = ffmpeg("avif", video(32, 32, 1), "-frames:v", "1", "-c:v", "libaom-av1", "-cpu-used", "8",
                "-still-picture", "1");
        copy(VideoFuzzTest.class, "avif", "valid-still.avif", still);
        write(VideoFuzzTest.class, "avif", "valid-generic-brand.avif", genericBrands(Fixtures.read(still)));
        copy(VideoFuzzTest.class, "avif", "valid-10bit-444.avif", ffmpeg("avif", video(16, 16, 1), "-frames:v",
                "1", "-c:v", "libaom-av1", "-cpu-used", "8", "-still-picture", "1", "-pix_fmt", "yuv444p10le"));
        copy(VideoFuzzTest.class, "avif", "valid-sequence.avifs", ffmpeg("avif", args(video(16, 16, 3)),
                "-c:v", "libaom-av1", "-cpu-used", "8"));
    }

    @Test
    @DisplayName("writes the AVIF seed of a sequence whose alpha track is timed unlike its color track")
    void avifSequenceAlpha() throws IOException, MediaException, InterruptedException {
        var color = ffmpeg("avif", video(16, 16, 5), "-c:v", "libaom-av1", "-cpu-used", "8", "-g", "2",
                "-keyint_min", "2");
        var alpha = ffmpeg("avif", java.util.List.of("-f", "lavfi", "-i",
                        "nullsrc=size=16x16:rate=10:duration=0.5,geq=lum='40+N*30':cb=128:cr=128,format=gray"),
                "-pix_fmt", "gray", "-c:v", "libaom-av1", "-cpu-used", "8", "-g", "3", "-keyint_min", "3");
        var builder = new com.github.auties00.smalt.testkit.HeifSequenceBuilder("avis", 1000, "avis", "msf1", "iso8",
                "mif1", "miaf");
        var colorTrack = sequenceTrack(builder, color, 100);
        var alphaTrack = sequenceTrack(builder, alpha, 35,
                com.github.auties00.smalt.testkit.HeifSequenceBuilder.auxi("urn:mpeg:mpegB:cicp:systems:auxiliary:alpha"));
        builder.reference("auxl", alphaTrack, colorTrack);
        write(VideoFuzzTest.class, "avif", "valid-sequence-alpha-timing.avifs", builder.build());
    }

    /** Adds the AV1 track of an AVIF sequence to a sequence, with its sync samples and a duration of its own per sample. */
    private static int sequenceTrack(com.github.auties00.smalt.testkit.HeifSequenceBuilder builder, Path file, int delta,
                                     byte[]... entryChildren) throws IOException, MediaException, InterruptedException {
        try (var source = com.github.auties00.smalt.io.MediaSource.of(file);
             var demuxer = new com.github.auties00.smalt.container.mp4.Mp4Demuxer(source)) {
            var track = (com.github.auties00.smalt.track.VideoTrack) demuxer.tracks().getFirst();
            var samples = new ArrayList<byte[]>();
            var sync = new ArrayList<Integer>();
            for (var packet = demuxer.read(); packet != null; packet = demuxer.read()) {
                if (packet.trackId() != track.id()) {
                    continue;
                }
                if (packet.keyframe()) {
                    sync.add(samples.size());
                }
                samples.add(packet.data());
            }
            var children = new ArrayList<byte[]>();
            children.add(com.github.auties00.smalt.testkit.HeifBuilder.av1C(track.codecConfig().orElseThrow()));
            children.addAll(java.util.List.of(entryChildren));
            var id = builder.track("av01", track.width(), track.height(), delta, samples, children.toArray(byte[][]::new));
            builder.syncSamples(id, sync.stream().mapToInt(Integer::intValue).toArray());
            return id;
        }
    }

    @Test
    @DisplayName("writes the seeds of the AV1 Annex B and tile list targets from the AV1 test streams")
    void av1Seeds() throws Exception {
        var annexB = "/com/github/auties00/smalt/video/av1/annexb/";
        ivfSeed("av1AnnexB", "valid-8bit-tiles.bin", 0, annexB + "annexb-8bit-tiles.ivf");
        ivfSeed("av1AnnexB", "valid-10bit-444.bin", 1, annexB + "annexb-10bit-444.ivf");
        var raw = resource(annexB + "annexb-raw.obu");
        var units = new ArrayList<FuzzPackets.Part>();
        for (var position = 0; position < raw.length; ) {
            long value = 0;
            var start = position;
            for (var i = 0; ; i++) {
                var b = raw[position + i] & 0xFF;
                value |= (long) (b & 0x7F) << (7 * i);
                if ((b & 0x80) == 0) {
                    start = position + i + 1;
                    break;
                }
            }
            var end = Math.toIntExact(start + value);
            units.add(new FuzzPackets.Part(Arrays.copyOfRange(raw, position, end), units.isEmpty()));
            position = end;
        }
        write(VideoFuzzTest.class, "av1AnnexB", "valid-raw-all-layers.bin", FuzzPackets.video(8, 0, 0, null, units));
        var grain = Av1FilmGrain.builder().randomSeed(1234)
                .lumaPoints(List.of(new Av1FilmGrain.ScalingPoint(0, 20), new Av1FilmGrain.ScalingPoint(255, 60)))
                .chromaPoints(List.of(new Av1FilmGrain.ScalingPoint(0, 30)), List.of(new Av1FilmGrain.ScalingPoint(
                        128, 20)))
                .arCoefficients(1, 7, new int[]{3, -2, 5, 1}, new int[]{1, 2, -1, 0, 9}, new int[]{0, -3, 2, 1, -7})
                .build();
        var grainUnits = metadataUnits(false, Av1FilmGrainTable.constant(grain));
        write(VideoFuzzTest.class, "av1Metadata", "valid-film-grain.bin", FuzzPackets.video(0, 32, 32, null,
                grainUnits));
        write(VideoFuzzTest.class, "av1Metadata", "valid-film-grain-skipped.bin", FuzzPackets.video(4, 32, 32, null,
                grainUnits));
        write(VideoFuzzTest.class, "av1Metadata", "valid-t35-timecode.bin", FuzzPackets.video(0, 32, 32, null,
                metadataUnits(true, null)));
        var lightField = "/com/github/auties00/smalt/video/av1/lightfield/";
        ivfSeed("av1TileList", "valid-testsrc2.bin", 4 << 4, lightField + "lightfield-testsrc2.ivf");
        ivfSeed("av1TileList", "valid-mandelbrot.bin", 3 << 4, lightField + "lightfield-mandelbrot.ivf");
    }

    /** Writes a seed of the frames of an IVF resource, as they are, with the size of its header. */
    private static void ivfSeed(String method, String name, int options, String resource) throws IOException {
        var data = resource(resource);
        var width = (data[12] & 0xFF) | (data[13] & 0xFF) << 8;
        var height = (data[14] & 0xFF) | (data[15] & 0xFF) << 8;
        write(VideoFuzzTest.class, method, name, FuzzPackets.video(options, width, height, null,
                parts(data, Integer.MAX_VALUE)));
    }

    /** Returns the first frames of an IVF file as packets, the first a keyframe. */
    private static ArrayList<FuzzPackets.Part> parts(byte[] data, int limit) {
        var parts = new ArrayList<FuzzPackets.Part>();
        for (var position = (data[6] & 0xFF) | (data[7] & 0xFF) << 8; position + 12 <= data.length
                && parts.size() < limit; ) {
            var size = (data[position] & 0xFF) | (data[position + 1] & 0xFF) << 8 | (data[position + 2] & 0xFF) << 16
                    | (data[position + 3] & 0xFF) << 24;
            position += 12;
            parts.add(new FuzzPackets.Part(Arrays.copyOfRange(data, position, position + size), parts.isEmpty()));
            position += size;
        }
        return parts;
    }

    /**
     * Returns two real-time AV1 frames of 32x32 samples, with film grain or with metadata OBUs: closed captions on
     * both, and on the first a T.35 message with an extended country code and a full timecode
     * ({@code metadata_timecode()} with counting type 4, {@code n_frames} 17, 9:13:42 and a 7-bit offset of 99).
     *
     * @param metadata whether to add the metadata OBUs
     * @param grain the film grain to signal, or {@code null} for none
     */
    private static ArrayList<FuzzPackets.Part> metadataUnits(boolean metadata, Av1FilmGrainTable grain)
            throws Exception {
        var pictures = Vp9TestVideo.synthesize(32, 32, 2);
        var packets = new ArrayList<Packet>();
        var builder = Av1EncoderOptions.forRealtime().toBuilder().dropFrames(false).bitrate(100_000)
                .timeBase(new Rational(1, 90_000));
        if (grain != null) {
            builder.filmGrain(grain);
        }
        try (var encoder = new Av1Encoder(32, 32, builder.build())) {
            for (var i = 0; i < 2; i++) {
                var side = metadata ? FrameSideData.builder().closedCaptions(new byte[]{(byte) 0xFC, 0x41,
                        (byte) (0x42 + i)}).build() : FrameSideData.NONE;
                Codecs.encode(encoder, new VideoFrame(pictures.get(i), i * 3000L, 3000, false, side), packets::add);
            }
            Codecs.finish(encoder, packets::add);
        }
        var obus = new ByteArrayOutputStream();
        obus.writeBytes(new byte[]{0x2A, 0x06, 0x04, (byte) 0xFF, 0x12, (byte) 0xAA, (byte) 0xBB, (byte) 0x80});
        obus.writeBytes(new byte[]{0x2A, 0x07, 0x05, 0x25, 0x08, (byte) 0xD4, 0x6A, 0x4F, (byte) 0x8E});
        var parts = new ArrayList<FuzzPackets.Part>();
        for (var i = 0; i < packets.size(); i++) {
            var data = i == 0 && metadata ? MetadataObus.insert(packets.get(i).data(), obus.toByteArray())
                    : packets.get(i).data();
            parts.add(new FuzzPackets.Part(data, i == 0));
        }
        return parts;
    }

    @Test
    @DisplayName("writes the seeds of the AV1 film grain table and first pass statistics targets")
    void av1EncoderSeeds() throws IOException {
        write(VideoFuzzTest.class, "av1FilmGrainTable", "valid-table.txt",
                GRAIN_TABLE.getBytes(java.nio.charset.StandardCharsets.ISO_8859_1));
        write(VideoFuzzTest.class, "av1FilmGrainTable", "valid-constant-luma.txt", ("filmgrn1\n"
                + "E 0 9223372036854775807 1 1234 1\n"
                + "\tp 0 6 1 9 0 1 128 192 256 128 192 256\n"
                + "\tsY 3  0 32 128 48 255 40\n"
                + "\tsCb 0\n"
                + "\tsCr 0\n"
                + "\tcY\n"
                + "\tcCb 0\n"
                + "\tcCr 0\n").getBytes(java.nio.charset.StandardCharsets.ISO_8859_1));
        write(VideoFuzzTest.class, "av1FirstPassStatistics", "valid-16x16-scene-cut.bin", statistics(16, 16, 6));
        write(VideoFuzzTest.class, "av1FirstPassStatistics", "valid-32x24-one-frame.bin", statistics(32, 24, 1));
    }

    /** A libaom-style table of three entries: parameters, no grain, and the first parameters again. */
    private static final String GRAIN_TABLE = "filmgrn1\n"
            + "E 0 10000000 1 7391 1\n"
            + "\tp 3 7 0 11 0 1 128 192 256 128 192 256\n"
            + "\tsY 6  0 20 40 28 94 30 144 28 196 26 255 24\n"
            + "\tsCb 2 0 18 255 16\n"
            + "\tsCr 2 0 15 255 14\n"
            + "\tcY 1 -2 3 -4 5 -6 7 -8 9 -10 11 -12 13 -14 15 -16 17 -18 19 -20 21 -22 23 -24\n"
            + "\tcCb 0 1 0 -1 0 1 0 -1 0 1 0 -1 0 1 0 -1 0 1 0 -1 0 1 0 -1 33\n"
            + "\tcCr 2 2 2 2 2 2 2 2 2 2 2 2 2 2 2 2 2 2 2 2 2 2 2 2 -7\n"
            + "E 10000000 20000000 0 0 0\n"
            + "E 20000000 30000000 1 10 0\n";

    /** Returns serialized first pass statistics of plausible measurements, the fourth frame a scene cut. */
    private static byte[] statistics(int width, int height, int frames) {
        var out = java.nio.ByteBuffer.allocate(24 + frames * 12 * 8);
        out.putLong(0x534D414C54465031L).putInt(1).putInt(width).putInt(height).putInt(frames);
        for (var i = 0; i < frames; i++) {
            var cut = i == 3;
            double[] values = {cut ? 900 : 120 + 10 * i, cut ? 850 : 30 + 2 * i, cut ? 860 : 40, cut ? 0.05 : 0.9,
                    cut ? 0.0 : 0.4, 0.1, 0.25, 0.0, 0.5, 1.5, -0.25, 1.0};
            for (var v : values) {
                out.putDouble(v);
            }
        }
        return out.array();
    }

    private static byte[] resource(String name) throws IOException {
        try (var input = FuzzSeedWriter.class.getResourceAsStream(name)) {
            return input.readAllBytes();
        }
    }

    private static void seed(String method, String name, Codec codec, int options, Path file) throws IOException,
            MediaException, InterruptedException {
        write(VideoFuzzTest.class, method, name, FuzzSeeds.packets(file, codec, options, 4));
    }

    @Test
    @DisplayName("writes the seeds of the AVIF gain map target: AVIF files with a tmap item that Smalt writes")
    void gainMaps() throws IOException, MediaException, MediaException.Unsupported {
        var base = com.github.auties00.smalt.image.RgbaPicture.allocate(24, 16, false);
        var bright = com.github.auties00.smalt.image.Rgba16Picture.allocate(24, 16, false);
        for (var i = 0; i < 24 * 16; i++) {
            for (var c = 0; c < 3; c++) {
                base.pixels()[i * 4 + c] = (byte) (i * (c + 3));
                bright.pixels()[i * 4 + c] = (short) (i * (c + 3) * 150);
            }
            base.pixels()[i * 4 + 3] = (byte) 0xFF;
            bright.pixels()[i * 4 + 3] = (short) 0xFFFF;
        }
        var pq = com.github.auties00.smalt.image.color.ColorProfile.of(new com.github.auties00.smalt.image.ColorInfo(
                com.github.auties00.smalt.image.MatrixCoefficients.IDENTITY,
                com.github.auties00.smalt.image.ColorRange.FULL, com.github.auties00.smalt.image.ColorPrimaries.BT709,
                com.github.auties00.smalt.image.TransferCharacteristics.PQ));
        var sdr = new com.github.auties00.smalt.image.DecodedImage(base,
                com.github.auties00.smalt.image.ImageFormat.AVIF, com.github.auties00.smalt.image.Orientation.NORMAL,
                24, 16, java.util.Optional.empty(), java.util.Optional.empty(), java.util.Optional.empty(),
                java.util.Optional.empty());
        var alternate = new com.github.auties00.smalt.image.DecodedImage(bright,
                com.github.auties00.smalt.image.ImageFormat.AVIF, com.github.auties00.smalt.image.Orientation.NORMAL,
                24, 16, java.util.Optional.empty(), java.util.Optional.empty(), java.util.Optional.empty(),
                java.util.Optional.of(pq));
        for (var multichannel : new boolean[]{false, true}) {
            var gainMap = com.github.auties00.smalt.image.gainmap.GainMaps.compute(sdr, alternate,
                    com.github.auties00.smalt.image.gainmap.GainMapComputeOptions.builder().multichannel(multichannel)
                            .build());
            com.github.auties00.smalt.testkit.fuzz.FuzzSeeds.write(VideoFuzzTest.class, "avifGainMap",
                    "valid-tmap-" + (multichannel ? "multichannel" : "gray") + ".avif",
                    com.github.auties00.smalt.image.avif.AvifEncoder.encode(base, gainMap));
        }
    }
}
