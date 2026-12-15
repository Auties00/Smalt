package com.github.auties00.smalt.aot.internal;

import com.github.auties00.smalt.aot.TrainingFamily;
import com.github.auties00.smalt.aot.TrainingRound;
import com.github.auties00.smalt.aot.TrainingWorkload;
import com.github.auties00.smalt.audio.AudioBuffer;
import com.github.auties00.smalt.audio.ChannelLayout;
import com.github.auties00.smalt.audio.aac.AacCompression;
import com.github.auties00.smalt.audio.aac.AacDecoder;
import com.github.auties00.smalt.audio.aac.AacDecoderOptions;
import com.github.auties00.smalt.audio.aac.AacEncoder;
import com.github.auties00.smalt.audio.aac.AacEncoderOptions;
import com.github.auties00.smalt.audio.aac.AacProfile;
import com.github.auties00.smalt.audio.ac3.Ac3Decoder;
import com.github.auties00.smalt.audio.ac3.Ac3DecoderOptions;
import com.github.auties00.smalt.audio.ac3.Ac3Encoder;
import com.github.auties00.smalt.audio.ac3.Ac3EncoderOptions;
import com.github.auties00.smalt.audio.ac3.Eac3Encoder;
import com.github.auties00.smalt.audio.ac3.Eac3EncoderOptions;
import com.github.auties00.smalt.audio.amr.AmrDecoder;
import com.github.auties00.smalt.audio.amr.AmrEncoder;
import com.github.auties00.smalt.audio.amr.AmrEncoderOptions;
import com.github.auties00.smalt.audio.amr.AmrMode;
import com.github.auties00.smalt.audio.amr.AmrVad;
import com.github.auties00.smalt.container.wav.WavDemuxer;
import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.image.ChromaFormat;
import com.github.auties00.smalt.image.ImageDecoderOptions;
import com.github.auties00.smalt.image.YuvPicture;
import com.github.auties00.smalt.image.heic.HeicDecoder;
import com.github.auties00.smalt.image.heic.HeicEncoder;
import com.github.auties00.smalt.image.heic.HeicEncoderOptions;
import com.github.auties00.smalt.internal.function.CheckedConsumer;
import com.github.auties00.smalt.internal.function.InterruptibleSupplier;
import com.github.auties00.smalt.track.DolbyVision;
import com.github.auties00.smalt.video.VideoDecoders;
import com.github.auties00.smalt.io.MediaSink;
import com.github.auties00.smalt.io.MediaSource;
import com.github.auties00.smalt.track.AudioTrack;
import com.github.auties00.smalt.track.Codec;
import com.github.auties00.smalt.track.Packet;
import com.github.auties00.smalt.track.Rational;
import com.github.auties00.smalt.video.FieldOrder;
import com.github.auties00.smalt.video.VideoFrame;
import com.github.auties00.smalt.video.VideoDecoderOptions;
import com.github.auties00.smalt.video.h264.H264Decoder;
import com.github.auties00.smalt.video.h264.H264DecoderOptions;
import com.github.auties00.smalt.video.h264.encoder.H264AdaptiveQuantization;
import com.github.auties00.smalt.video.h264.encoder.H264Encoder;
import com.github.auties00.smalt.video.h264.encoder.H264EncoderOptions;
import com.github.auties00.smalt.video.h264.encoder.H264EncoderSpeed;
import com.github.auties00.smalt.video.h264.encoder.H264FieldCoding;
import com.github.auties00.smalt.video.h264.encoder.H264FirstPass;
import com.github.auties00.smalt.video.h264.encoder.H264FirstPassStats;
import com.github.auties00.smalt.video.h264.encoder.H264PacketFormat;
import com.github.auties00.smalt.video.h264.encoder.H264Profile;
import com.github.auties00.smalt.video.h264.encoder.H264RateControl;
import com.github.auties00.smalt.video.hevc.HevcDecoder;
import com.github.auties00.smalt.video.hevc.HevcDecoderOptions;
import com.github.auties00.smalt.video.hevc.encoder.HevcEncoder;
import com.github.auties00.smalt.video.hevc.encoder.HevcEncoderOptions;
import com.github.auties00.smalt.video.hevc.encoder.HevcEncoderSpeed;
import com.github.auties00.smalt.video.hevc.encoder.HevcPictureHash;
import com.github.auties00.smalt.video.hevc.encoder.HevcProfile;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.function.Consumer;

import static com.github.auties00.smalt.aot.internal.VideoStreams.HEIGHT;
import static com.github.auties00.smalt.aot.internal.VideoStreams.TIME_BASE;
import static com.github.auties00.smalt.aot.internal.VideoStreams.WIDTH;
import static com.github.auties00.smalt.aot.internal.WorkloadFactory.file;
import static com.github.auties00.smalt.aot.internal.WorkloadFactory.realtime;

/**
 * Creates the workloads of {@link TrainingFamily#MPEG}, the codecs of {@code smalt-mpeg}: H.264, HEVC, HEIC, AAC,
 * AC-3 and E-AC-3 and AMR, each keeping its codecs
 * across rounds as a long-running application does; {@link MpegStreamWorkloads} adds the coding tools only bundled
 * reference streams exercise.
 */
final class MpegWorkloads {
    /**
     * The bitrate of the H.264 streams, in bits per second.
     */
    private static final int BITRATE = 800_000;

    /**
     * Prevents instantiation.
     */
    private MpegWorkloads() {
        throw new AssertionError();
    }

    /**
     * Returns the factories of the family's workloads.
     *
     * @return the factories, in order
     */
    static List<WorkloadFactory> factories() {
        var factories = new ArrayList<>(codecFactories());
        factories.addAll(MpegStreamWorkloads.factories());
        return List.copyOf(factories);
    }

    /**
     * Returns the factories of the workloads that code with Smalt's encoders or decode bundled H.264 streams.
     *
     * @return the factories, in order
     */
    private static List<WorkloadFactory> codecFactories() {
        return List.of(
                realtime("h264-encode-rt-t1", () -> h264Encode(1, null, null)),
                realtime("h264-encode-rt-tools", MpegWorkloads::h264RealtimeTools),
                realtime("h264-encode-rt-t2", () -> h264Encode(2, null, null)),
                realtime("h264-decode-rt-t1", () -> h264Decode(1, true)),
                realtime("h264-session-t2", () -> VideoStreams.session("h264-session-t2", Codec.H264,
                        () -> new H264Encoder(WIDTH, HEIGHT, H264EncoderOptions.forRealtime().toBuilder()
                                .timeBase(TIME_BASE).bitrate(BITRATE).threads(2).build()),
                        track -> new H264Decoder(track, H264DecoderOptions.forRealtime()))),
                realtime("hevc-encode-rt-t1", () -> hevcEncode("hevc-encode-rt-t1",
                        HevcEncoderOptions.forRealtime().toBuilder().timeBase(TIME_BASE).bitrate(BITRATE).build())),
                realtime("hevc-encode-rt-t2", () -> hevcEncode("hevc-encode-rt-t2",
                        HevcEncoderOptions.forRealtime().toBuilder().timeBase(TIME_BASE).bitrate(BITRATE).threads(2)
                                .build())),
                realtime("hevc-decode-rt-t1", () -> hevcDecode(1, true)),
                realtime("ac3-encode-rt", () -> ac3Realtime(6)),
                realtime("eac3-rt", () -> eac3("eac3-rt", Eac3EncoderOptions.forRealtime(), 6)),
                realtime("aac-encode-retarget", () -> aacRetarget(6)),
                realtime("aac-decode-loss", () -> aacLossyDecode("aac-decode-loss", false, 4)),
                realtime("heaac-decode-loss", () -> aacLossyDecode("heaac-decode-loss", true, 4)),
                realtime("amr-nb-decode-loss", () -> amrLossyDecode(2)),
                realtime("ac3-decode-loss", () -> ac3LossyDecode(4)),
                file("h264-encode-balanced-main-t2", () -> h264Encode(2, H264EncoderSpeed.BALANCED, H264Profile.MAIN)),
                file("h264-encode-fast-high-t1", () -> h264Encode(1, H264EncoderSpeed.FAST, H264Profile.HIGH)),
                file("h264-encode-fastest-baseline-t1",
                        () -> h264Encode(1, H264EncoderSpeed.FASTEST, H264Profile.CONSTRAINED_BASELINE)),
                file("h264-encode-extended", MpegWorkloads::h264ExtendedEncode),
                file("h264-encode-tuning", MpegWorkloads::h264TuningEncode),
                file("h264-decode-extended", MpegWorkloads::h264ExtendedDecode),
                file("h264-encode-separate-planes", MpegWorkloads::h264SeparatePlanesEncode),
                file("h264-decode-separate-planes", MpegWorkloads::h264SeparatePlanesDecode),
                file("h264-decode-t1", () -> h264Decode(1, false)),
                file("h264-decode-t2", () -> h264Decode(2, false)),
                file("h264-decode-film-grain-t2", () -> h264FilmGrainDecode(2)),
                file("h264-svc-decode", MpegWorkloads::h264ScalableDecode),
                file("h264-3davc-decode", MpegWorkloads::h264Avc3dDecode),
                file("hevc-encode-fast-b-t2", () -> hevcEncode("hevc-encode-fast-b-t2",
                        hevcFileOptions(HevcEncoderSpeed.FAST, 2).toBuilder().bFrames(3).build())),
                file("hevc-encode-balanced-t1", () -> hevcEncode("hevc-encode-balanced-t1",
                        hevcFileOptions(HevcEncoderSpeed.BALANCED, 1))),
                file("hevc-encode-slow-main10-t2", () -> hevcEncode("hevc-encode-slow-main10-t2",
                        hevcFileOptions(HevcEncoderSpeed.SLOW, 2).toBuilder().profile(HevcProfile.MAIN_10)
                                .bitDepth(10).pictureHash(HevcPictureHash.MD5).build())),
                file("hevc-encode-444-lossless-t1", () -> hevcEncode("hevc-encode-444-lossless-t1",
                        hevcFileOptions(HevcEncoderSpeed.FAST, 1).toBuilder().profile(HevcProfile.MAIN_444)
                                .chromaFormat(ChromaFormat.YUV444).lossless(true).build())),
                file("hevc-encode-422-main10-t2", () -> hevcEncode("hevc-encode-422-main10-t2",
                        hevcFileOptions(HevcEncoderSpeed.BALANCED, 2).toBuilder().profile(HevcProfile.MAIN_422_10)
                                .chromaFormat(ChromaFormat.YUV422).bitDepth(10).build())),
                file("hevc-encode-still", MpegWorkloads::hevcStillEncode),
                file("heic-encode", MpegWorkloads::heicEncode),
                file("heic-decode", MpegWorkloads::heicDecode),
                file("hevc-decode-t1", () -> hevcDecode(1, false)),
                file("dolby-vision-reconstruct-t2", () -> dolbyVisionReconstruct(2)),
                file("hevc-decode-t2", () -> hevcDecode(2, false)),
                file("aac-encode", () -> aacEncode(6)),
                file("aac-960-surround-encode", () -> aacShortFrameSurroundEncode(3)),
                file("heaac-encode", () -> aacHighEfficiencyEncode("heaac-encode", AacProfile.HE, 6)),
                file("heaacv2-encode", () -> aacHighEfficiencyEncode("heaacv2-encode", AacProfile.HE_V2, 6)),
                file("aac-decode", () -> aacDecode("aac-decode", false, false, 6)),
                file("heaac-decode", () -> aacDecode("heaac-decode", true, false, 6)),
                file("heaacv2-decode", () -> aacDecode("heaacv2-decode", true, true, 6)),
                file("aac-drc-decode", () -> aacDynamicRangeDecode("aac-drc-decode", false, AacCompression.LIGHT, 4)),
                file("heaac-drc-decode", () -> aacDynamicRangeDecode("heaac-drc-decode", true, AacCompression.HEAVY, 4)),
                file("ac3", () -> ac3(6)),
                file("eac3", () -> eac3("eac3", Eac3EncoderOptions.defaults(), 6)),
                file("eac3-tpnp-holdback", () -> eac3Holdback(4)),
                file("iec61937-wav", () -> iec61937(4)),
                file("aac-wav", () -> aacWave(4)),
                file("amr-nb-encode", () -> amrEncode("amr-nb-encode", Codec.AMR_NB, 4)),
                file("amr-nb-decode", () -> amrDecode("amr-nb-decode", Codec.AMR_NB, 1)),
                file("amr-nb-dtx-encode", () -> amrDtxEncode(4)),
                file("amr-wb-encode", () -> amrEncode("amr-wb-encode", Codec.AMR_WB, 4)),
                file("amr-wb-decode", () -> amrDecode("amr-wb-decode", Codec.AMR_WB, 1)));
    }

    /**
     * Returns a workload that encodes with the H.264 encoder.
     *
     * @param threads the encoder threads
     * @param speed   the speed of the file preset, or {@code null} for the real-time preset
     * @param profile the profile of the file preset, or {@code null} for the real-time preset
     * @return the workload
     */
    private static TrainingWorkload h264Encode(int threads, H264EncoderSpeed speed, H264Profile profile)
            throws MediaException.LimitExceeded {
        var realtime = speed == null;
        var options = realtime
                ? H264EncoderOptions.forRealtime().toBuilder().timeBase(TIME_BASE).bitrate(BITRATE).threads(threads).build()
                : fileOptions(profile, speed, threads);
        var name = realtime ? "h264-encode-rt-t" + threads
                : "h264-encode-" + speed.name().toLowerCase(Locale.ROOT) + "-"
                + (profile == H264Profile.CONSTRAINED_BASELINE ? "baseline" : profile.name().toLowerCase(Locale.ROOT))
                + "-t" + threads;
        return VideoStreams.encode(name, new H264Encoder(WIDTH, HEIGHT, options));
    }

    /**
     * Returns the options of the HEVC file workloads: the file preset at a speed and thread count, with the
     * training time base and bitrate.
     *
     * @param speed the encoder speed
     * @param threads the encoder threads
     * @return the options
     */
    private static HevcEncoderOptions hevcFileOptions(HevcEncoderSpeed speed, int threads) {
        return HevcEncoderOptions.forFile().toBuilder().timeBase(TIME_BASE).bitrate(BITRATE).speed(speed)
                .threads(threads).build();
    }

    /**
     * Returns a workload that encodes with the HEVC encoder.
     *
     * @param name the workload name
     * @param options the encoder options
     * @return the workload
     */
    private static TrainingWorkload hevcEncode(String name, HevcEncoderOptions options)
            throws MediaException.LimitExceeded {
        return VideoStreams.encode(name, new HevcEncoder(WIDTH, HEIGHT, options));
    }

    /**
     * Returns a workload that codes single pictures with the Main Still Picture profile, as HEIC images are coded.
     *
     * @return the workload
     */
    private static TrainingWorkload hevcStillEncode() {
        var pictures = SyntheticVideo.natural(WIDTH, HEIGHT, 2);
        return TrainingWorkload.of("hevc-encode-still", () -> {
            for (var picture : pictures) {
                try (var encoder = new HevcEncoder(WIDTH, HEIGHT, HevcEncoderOptions.forStillPicture())) {
                    Codecs.encode(encoder, new VideoFrame(picture, 0, 1, true),
                            packet -> {
                            });
                    Codecs.finish(encoder, packet -> {
                    });
                }
            }
        });
    }

    /**
     * Returns a workload that encodes HEIC images: a 384x256 picture with alpha, the same picture as a 10-bit
     * grid of 128-sample images on two threads and losslessly, and an animation with alpha and predicted frames.
     *
     * @return the workload
     */
    private static TrainingWorkload heicEncode() {
        var alpha = SyntheticImages.rgba(SyntheticVideo.natural(384, 256, 1).getFirst(), true);
        var frames = SyntheticVideo.natural(128, 96, 4);
        var grid = HeicEncoderOptions.ofQuality(70).toBuilder().bitDepth(10).gridTileSize(128).threads(2).build();
        var animation = HeicEncoderOptions.ofQuality(60).toBuilder().speed(HevcEncoderSpeed.FAST).threads(1).build();
        return TrainingWorkload.of("heic-encode", () -> {
            Blackhole.consume(HeicEncoder.encode(alpha, HeicEncoderOptions.defaults()).length);
            Blackhole.consume(HeicEncoder.encode(alpha, grid).length);
            Blackhole.consume(HeicEncoder.encode(alpha, HeicEncoderOptions.forLossless()).length);
            var sink = MediaSink.memory();
            try (var writer = HeicEncoder.openAnimationWriter(128, 96, animation, sink)) {
                for (var frame : frames) {
                    writer.write(SyntheticImages.rgba(frame, true), 40_000);
                }
                writer.finish();
            }
            Blackhole.consume(sink.toByteArray().length);
        });
    }

    /**
     * Returns a workload that probes and decodes HEIC files of the HEIC encoder: a picture with alpha, a region of
     * a grid, a 10-bit picture at its full depth, and an animation with alpha and reordered samples played and
     * sought back.
     *
     * @return the workload
     */
    private static TrainingWorkload heicDecode() throws IOException, MediaException.Unsupported,
            MediaException.LimitExceeded, MediaException.CapacityExceeded, InterruptedException {
        var picture = SyntheticImages.rgba(SyntheticVideo.natural(384, 256, 1).getFirst(), true);
        var still = HeicEncoder.encode(picture, HeicEncoderOptions.defaults());
        var grid = HeicEncoder.encode(picture, HeicEncoderOptions.ofQuality(60).toBuilder().gridTileSize(64)
                .speed(HevcEncoderSpeed.FASTEST).build());
        var deep = HeicEncoder.encode(picture, HeicEncoderOptions.forArchive().toBuilder()
                .speed(HevcEncoderSpeed.FASTEST).build());
        var sink = MediaSink.memory();
        try (var writer = HeicEncoder.openAnimationWriter(128, 96, HeicEncoderOptions.ofQuality(60).toBuilder()
                .speed(HevcEncoderSpeed.FASTEST).build(), sink)) {
            for (var frame : SyntheticVideo.natural(128, 96, 5)) {
                writer.write(SyntheticImages.rgba(frame, true), 40_000);
            }
            writer.finish();
        }
        var animated = sink.toByteArray();
        var region = ImageDecoderOptions.builder().region(100, 70, 120, 90).build();
        var highBitDepth = ImageDecoderOptions.builder().highBitDepth(true).build();
        return TrainingWorkload.of("heic-decode", () -> {
            Blackhole.consume(HeicDecoder.probe(MediaSource.of(still)).hashCode());
            Blackhole.consume(HeicDecoder.decode(MediaSource.of(still)).picture().width());
            Blackhole.consume(HeicDecoder.decode(MediaSource.of(grid), region).picture().width());
            Blackhole.consume(HeicDecoder.decode(MediaSource.of(deep), highBitDepth).picture().width());
            try (var reader = HeicDecoder.openAnimation(MediaSource.of(animated))) {
                for (var frame = reader.read(); frame != null; frame = reader.read()) {
                    Blackhole.consume(frame.picture().width());
                }
                reader.seek(40_000);
                Blackhole.consume(reader.read().picture().width());
            }
        });
    }

    /**
     * Returns a workload that decodes an HEVC stream of the HEVC encoder, with B pictures, wavefront substreams,
     * the sample adaptive offset and decoded picture hashes, which the decoder verifies.
     *
     * @param threads the decoder threads
     * @param realtime whether the stream is coded without B pictures, as real-time streams are
     * @return the workload
     */
    private static TrainingWorkload hevcDecode(int threads, boolean realtime)
            throws MediaException, InterruptedException {
        var encoder = new HevcEncoder(WIDTH, HEIGHT, hevcFileOptions(HevcEncoderSpeed.FASTEST, 2).toBuilder()
                .bFrames(realtime ? 0 : 3).pictureHash(HevcPictureHash.MD5).build());
        var codecConfig = encoder.codecConfig();
        var packets = VideoStreams.encodeAll(encoder, SyntheticVideo.natural(WIDTH, HEIGHT,
                VideoStreams.DECODED_FRAMES / 2));
        var decoder = new HevcDecoder(VideoStreams.track(Codec.HEVC, codecConfig.orElse(null)),
                HevcDecoderOptions.builder().threads(threads).hashVerification(true).build());
        return VideoStreams.decode((realtime ? "hevc-decode-rt-t" : "hevc-decode-t") + threads, packets, decoder);
    }

    /**
     * Returns a workload that decodes a profile 5 Dolby Vision stream through {@link VideoDecoders}, which reconstructs
     * its pictures from their reference processing units.
     *
     * @param threads the decoder threads
     * @return the workload
     */
    private static TrainingWorkload dolbyVisionReconstruct(int threads)
            throws MediaException, InterruptedException {
        var encoder = new HevcEncoder(WIDTH, HEIGHT, hevcFileOptions(HevcEncoderSpeed.FASTEST, 2).toBuilder()
                .profile(HevcProfile.MAIN_10).bitDepth(10).build());
        var codecConfig = encoder.codecConfig();
        var packets = SyntheticDolbyVision.withRpus(VideoStreams.encodeAll(encoder, SyntheticVideo.natural(WIDTH, HEIGHT,
                VideoStreams.DECODED_FRAMES / 4)));
        var track = VideoStreams.track(Codec.HEVC, codecConfig.orElse(null)).toBuilder()
                .dolbyVision(DolbyVision.of(5, 1, 0)).build();
        var decoder = VideoDecoders.create(track, VideoDecoderOptions.builder().threads(threads).highBitDepth(true).build());
        return VideoStreams.decode("dolby-vision-reconstruct-t" + threads, packets, decoder);
    }

    /**
     * Returns a workload that encodes with the real-time H.264 stream tools: a slice size limit with fixed
     * slices, periodic intra refresh, and three temporal layers.
     *
     * @return the workload
     */
    private static TrainingWorkload h264RealtimeTools() throws MediaException.LimitExceeded {
        var base = H264EncoderOptions.forRealtime().toBuilder().timeBase(TIME_BASE).bitrate(BITRATE);
        var encoders = List.of(new H264Encoder(WIDTH, HEIGHT, base.slices(2).maxSliceBytes(1200).build()),
                new H264Encoder(WIDTH, HEIGHT, base.slices(1).noMaxSliceBytes().intraRefresh(8).build()),
                new H264Encoder(WIDTH, HEIGHT, base.noIntraRefresh().temporalLayers(3).build()));
        var rounds = new ArrayList<TrainingRound>();
        for (var encoder : encoders) {
            rounds.add(VideoStreams.encodeRound(encoder));
        }
        return TrainingWorkload.of("h264-encode-rt-tools", () -> VideoStreams.runAll(rounds));
    }

    /**
     * Returns a workload that encodes with the tuning options of the H.264 encoder: a two-pass encode, its first
     * pass included, constant bitrate streams that signal a hypothetical reference decoder in both engines, and
     * the adaptive quantization modes with texture retention in mode decision.
     *
     * @return the workload
     */
    private static TrainingWorkload h264TuningEncode() throws MediaException, InterruptedException {
        var pictures = SyntheticVideo.natural(WIDTH, HEIGHT, VideoStreams.ENCODED_FRAMES);
        var file = fileOptions(H264Profile.MAIN, H264EncoderSpeed.FAST, 1);
        InterruptibleSupplier<H264FirstPassStats, MediaException> firstPass = () -> {
            var pass = new H264FirstPass(WIDTH, HEIGHT, file);
            for (var i = 0; i < pictures.size(); i++) {
                pass.add(new VideoFrame(pictures.get(i), i, 1, false));
            }
            return pass.finish();
        };
        var hrd = file.toBuilder().rateControl(H264RateControl.CONSTANT_BITRATE).packetFormat(H264PacketFormat.ANNEX_B)
                .hrd(true);
        var encoders = List.of(
                new H264Encoder(WIDTH, HEIGHT, file.toBuilder().firstPassStats(firstPass.get()).build()),
                new H264Encoder(WIDTH, HEIGHT, hrd.build()),
                new H264Encoder(WIDTH, HEIGHT, hrd.profile(H264Profile.HIGH_10).bitDepth(10)
                        .adaptiveQuantization(H264AdaptiveQuantization.AUTO_VARIANCE_DARK).build()),
                new H264Encoder(WIDTH, HEIGHT, file.toBuilder().speed(H264EncoderSpeed.BALANCED)
                        .adaptiveQuantization(H264AdaptiveQuantization.AUTO_VARIANCE).psychovisualStrength(1).build()));
        var rounds = new ArrayList<TrainingRound>();
        for (var encoder : encoders) {
            rounds.add(VideoStreams.encodeRound(encoder));
        }
        return TrainingWorkload.of("h264-encode-tuning", () -> {
            Blackhole.consume(firstPass.get().frameCount());
            VideoStreams.runAll(rounds);
        });
    }

    /**
     * The number of frames each stream of the extended workloads codes per round, half of
     * {@link VideoStreams#ENCODED_FRAMES}, which keeps a round of the twelve streams short: every training cycle
     * runs one round of every workload.
     */
    static final int EXTENDED_FRAMES = VideoStreams.ENCODED_FRAMES / 2;

    /**
     * The number of frames of each stream the extended decode workload decodes per round.
     */
    static final int EXTENDED_DECODED_FRAMES = VideoStreams.DECODED_FRAMES / 8;

    /**
     * The options of the streams of the H.264 extended engine the extended workloads code and decode, each selecting
     * decoder paths the others do not: the High profile's 4:0:0, macroblock pairs, field pictures with CABAC and
     * field pictures with CAVLC; the High 10 profile's 10-bit 4:2:0; the High 4:2:2 profile's 10-bit macroblock pairs
     * and 8-bit field pictures; and the High 4:4:4 Predictive profile's lossless 4:4:4, lossy 4:4:4 macroblock
     * pairs, lossy 10-bit 4:4:4, lossless 4:2:0 with CAVLC and lossless 4:2:2 macroblock pairs with CAVLC. The
     * CABAC streams have B pictures; CAVLC streams have none. The interlaced streams code
     * {@linkplain SyntheticVideo#interlaced interlaced content}, so their frames of macroblock pairs mix field and
     * frame pairs.
     *
     * @return the options, in a fixed order
     */
    static List<H264EncoderOptions> extendedOptions() {
        var base = H264EncoderOptions.forFile().toBuilder().timeBase(TIME_BASE).bitrate(BITRATE)
                .speed(H264EncoderSpeed.FAST).build();
        return List.of(
                base.toBuilder().profile(H264Profile.HIGH_10).bitDepth(10).build(),
                base.toBuilder().profile(H264Profile.HIGH_422).chromaFormat(ChromaFormat.YUV422).bitDepth(10)
                        .fieldOrder(FieldOrder.TOP_FIRST).fieldCoding(H264FieldCoding.MBAFF).build(),
                base.toBuilder().profile(H264Profile.HIGH_422).chromaFormat(ChromaFormat.YUV422)
                        .fieldOrder(FieldOrder.BOTTOM_FIRST).fieldCoding(H264FieldCoding.FIELD_PICTURES).build(),
                base.toBuilder().profile(H264Profile.HIGH_444_PREDICTIVE).chromaFormat(ChromaFormat.YUV444)
                        .lossless(true).build(),
                base.toBuilder().profile(H264Profile.HIGH_444_PREDICTIVE).chromaFormat(ChromaFormat.YUV444)
                        .fieldOrder(FieldOrder.TOP_FIRST).fieldCoding(H264FieldCoding.MBAFF).build(),
                base.toBuilder().profile(H264Profile.HIGH_444_PREDICTIVE).chromaFormat(ChromaFormat.YUV444)
                        .bitDepth(10).build(),
                base.toBuilder().profile(H264Profile.HIGH_444_PREDICTIVE).lossless(true).cavlc(true).build(),
                base.toBuilder().profile(H264Profile.HIGH_444_PREDICTIVE).chromaFormat(ChromaFormat.YUV422)
                        .lossless(true).fieldOrder(FieldOrder.TOP_FIRST).fieldCoding(H264FieldCoding.MBAFF)
                        .cavlc(true).build(),
                base.toBuilder().profile(H264Profile.HIGH).chromaFormat(ChromaFormat.MONOCHROME).build(),
                base.toBuilder().profile(H264Profile.HIGH).fieldOrder(FieldOrder.TOP_FIRST)
                        .fieldCoding(H264FieldCoding.MBAFF).build(),
                base.toBuilder().profile(H264Profile.HIGH).fieldOrder(FieldOrder.BOTTOM_FIRST)
                        .fieldCoding(H264FieldCoding.FIELD_PICTURES).build(),
                base.toBuilder().profile(H264Profile.HIGH).fieldOrder(FieldOrder.BOTTOM_FIRST)
                        .fieldCoding(H264FieldCoding.FIELD_PICTURES).cavlc(true).build());
    }

    /**
     * Returns a workload that encodes with the H.264 extended engine: high bit depths, 4:2:2, 4:4:4, 4:0:0,
     * lossless coding, macroblock pairs, field pictures, B pictures and CAVLC, {@link #EXTENDED_FRAMES} frames of
     * each stream per round.
     *
     * @return the workload
     */
    private static TrainingWorkload h264ExtendedEncode() throws MediaException.LimitExceeded {
        var rounds = new ArrayList<TrainingRound>();
        for (var option : extendedOptions()) {
            rounds.add(VideoStreams.encodeRound(new H264Encoder(WIDTH, HEIGHT, option),
                    trainingInput(option, EXTENDED_FRAMES)));
        }
        return TrainingWorkload.of("h264-encode-extended", () -> VideoStreams.runAll(rounds));
    }

    /**
     * Returns a workload that decodes the streams of {@link #extendedOptions()}, which select the decoder's high bit
     * depth, 4:2:2, 4:4:4, lossless, macroblock pair and field picture paths with both entropy coders.
     *
     * @return the workload
     */
    private static TrainingWorkload h264ExtendedDecode() throws MediaException, InterruptedException {
        var rounds = new ArrayList<TrainingRound>();
        for (var options : extendedOptions()) {
            var stream = extendedStream(options);
            rounds.add(VideoStreams.decodeRound(stream.packets(), extendedDecoder(stream.codecConfig())));
        }
        return TrainingWorkload.of("h264-decode-extended", () -> VideoStreams.runAll(rounds));
    }

    /**
     * Synthesizes the pictures an H.264 training stream codes: {@linkplain SyntheticVideo#interlaced interlaced
     * content} in the stream's field order for an interlaced stream, {@linkplain SyntheticVideo#natural natural
     * content} otherwise.
     *
     * @param options the encoder options
     * @param frames the number of frames
     * @return the pictures, in presentation order
     */
    static List<YuvPicture> trainingInput(H264EncoderOptions options, int frames) {
        return switch (options.fieldOrder()) {
            case PROGRESSIVE -> SyntheticVideo.natural(WIDTH, HEIGHT, frames);
            case TOP_FIRST -> SyntheticVideo.interlaced(WIDTH, HEIGHT, frames, true);
            case BOTTOM_FIRST -> SyntheticVideo.interlaced(WIDTH, HEIGHT, frames, false);
        };
    }

    /**
     * A stream of the extended workloads.
     *
     * @param codecConfig the {@code AVCDecoderConfigurationRecord}, or {@code null} if the encoder writes none
     * @param packets the packets, in decoding order
     */
    record ExtendedStream(byte[] codecConfig, List<Packet> packets) {
    }

    /**
     * Encodes {@link #EXTENDED_DECODED_FRAMES} frames of {@link #trainingInput} with the given options.
     *
     * @param options the encoder options, one of {@link #extendedOptions()}
     * @return the stream
     */
    static ExtendedStream extendedStream(H264EncoderOptions options)
            throws MediaException.LimitExceeded, InterruptedException {
        var encoder = new H264Encoder(WIDTH, HEIGHT, options);
        var codecConfig = encoder.codecConfig().orElse(null);
        var packets = VideoStreams.encodeAll(encoder, trainingInput(options, EXTENDED_DECODED_FRAMES));
        return new ExtendedStream(codecConfig, packets);
    }

    /**
     * Returns the decoder the extended and separate-plane decode workloads decode a stream with, which keeps high
     * bit depth samples.
     *
     * @param codecConfig the {@code AVCDecoderConfigurationRecord}, or {@code null} if the stream carries its
     *                    parameter sets in band
     * @return the decoder
     */
    static H264Decoder extendedDecoder(byte[] codecConfig) throws MediaException, InterruptedException {
        return new H264Decoder(VideoStreams.track(Codec.H264, codecConfig),
                H264DecoderOptions.builder().highBitDepth(true).build());
    }

    /**
     * The options of the 4:4:4 streams with separately coded color planes the separate-plane workloads code and
     * decode: 8-bit CABAC with B pictures, 10-bit CAVLC field pictures and lossless macroblock pairs.
     *
     * @return the options
     */
    private static List<H264EncoderOptions> separatePlaneOptions() {
        var base = H264EncoderOptions.forFile().toBuilder().timeBase(TIME_BASE).bitrate(BITRATE)
                .speed(H264EncoderSpeed.FAST).profile(H264Profile.HIGH_444_PREDICTIVE)
                .chromaFormat(ChromaFormat.YUV444).separateColorPlanes(true);
        return List.of(
                base.bitDepth(8).build(),
                base.bitDepth(10).cavlc(true).fieldOrder(FieldOrder.TOP_FIRST)
                        .fieldCoding(H264FieldCoding.FIELD_PICTURES).build(),
                base.bitDepth(8).cavlc(false).fieldCoding(H264FieldCoding.MBAFF).lossless(true).build());
    }

    /**
     * Returns a workload that encodes 4:4:4 streams whose color planes the H.264 extended engine codes as three
     * monochrome pictures each.
     *
     * @return the workload
     */
    private static TrainingWorkload h264SeparatePlanesEncode() throws MediaException.LimitExceeded {
        var rounds = new ArrayList<TrainingRound>();
        for (var option : separatePlaneOptions()) {
            rounds.add(VideoStreams.encodeRound(new H264Encoder(WIDTH, HEIGHT, option),
                    trainingInput(option, VideoStreams.ENCODED_FRAMES)));
        }
        return TrainingWorkload.of("h264-encode-separate-planes", () -> VideoStreams.runAll(rounds));
    }

    /**
     * Returns a workload that decodes 4:4:4 streams with separately coded color planes, which select the
     * decoder's per-plane slice dispatch and monochrome plane frames.
     *
     * @return the workload
     */
    private static TrainingWorkload h264SeparatePlanesDecode() throws MediaException, InterruptedException {
        var rounds = new ArrayList<TrainingRound>();
        for (var options : separatePlaneOptions()) {
            var encoder = new H264Encoder(WIDTH, HEIGHT, options);
            var codecConfig = encoder.codecConfig().orElse(null);
            var packets = VideoStreams.encodeAll(encoder, trainingInput(options, VideoStreams.DECODED_FRAMES / 8));
            rounds.add(VideoStreams.decodeRound(packets, extendedDecoder(codecConfig)));
        }
        return TrainingWorkload.of("h264-decode-separate-planes", () -> VideoStreams.runAll(rounds));
    }

    /**
     * Returns a workload that decodes a High profile H.264 stream of the file encoder.
     *
     * @param threads  the decoder threads
     * @param realtime whether the decoder runs its low-delay real-time preset
     * @return the workload
     */
    private static TrainingWorkload h264Decode(int threads, boolean realtime)
            throws MediaException, InterruptedException {
        var encoder = new H264Encoder(WIDTH, HEIGHT, fileOptions(H264Profile.HIGH, H264EncoderSpeed.FAST, 2));
        var codecConfig = encoder.codecConfig();
        var packets = VideoStreams.encodeAll(encoder, SyntheticVideo.natural(WIDTH, HEIGHT, VideoStreams.DECODED_FRAMES / 2));
        var options = realtime ? H264DecoderOptions.forRealtime() : H264DecoderOptions.defaults();
        var decoder = new H264Decoder(VideoStreams.track(Codec.H264, codecConfig.orElse(null)),
                options.toBuilder().threads(threads).build());
        return VideoStreams.decode((realtime ? "h264-decode-rt-t" : "h264-decode-t") + threads, packets, decoder);
    }

    /**
     * The scalable H.264 streams decoded by {@link #h264ScalableDecode()}: coarse-grain quality layers over
     * temporal layers of hierarchical P pictures, medium-grain quality layers with hierarchical B pictures, CABAC
     * and key pictures, dyadic and non-dyadic spatial layers, and spatial layers of macroblock-adaptive frames
     * over interlaced and progressive base layers, each of synthetic scenes coded by the JSVM reference encoder
     * ({@code tools/testdata/h264-svc/make-vectors.py}).
     */
    private static final List<String> SCALABLE_STREAMS = List.of("svc-cgs-temporal", "svc-mgs-keys", "svc-spatial",
            "svc-mbaff-spatial", "svc-progressive-mbaff");

    /**
     * Returns a workload that decodes scalable H.264 streams at their highest layer and at their base and
     * intermediate layers, which select the inter-layer intra, motion and residual prediction of the scalable
     * decoder and its resampling.
     *
     * @return the workload
     */
    private static TrainingWorkload h264ScalableDecode() throws MediaException, InterruptedException {
        var rounds = new ArrayList<TrainingRound>();
        for (var name : SCALABLE_STREAMS) {
            byte[] stream;
            try (var input = MpegWorkloads.class.getResourceAsStream("svc/" + name + ".264")) {
                stream = input.readAllBytes();
            } catch (java.io.IOException | NullPointerException exception) {
                throw new IllegalStateException("missing training stream " + name, exception);
            }
            var packets = List.of(new Packet(1, stream, Packet.NO_TIMESTAMP, Packet.NO_TIMESTAMP, 0, true));
            for (var layer : new int[]{-1, 16, 1}) {
                var options = H264DecoderOptions.builder();
                if (layer < 0) {
                    options.highestLayer();
                } else {
                    options.targetLayer(layer >> 4, layer & 15);
                }
                rounds.add(VideoStreams.decodeRound(packets, new H264Decoder(VideoStreams.track(Codec.H264, null),
                        options.build())));
            }
        }
        return TrainingWorkload.of("h264-svc-decode", () -> VideoStreams.runAll(rounds));
    }

    /**
     * Returns a workload that decodes two 3D-AVC streams with their texture and depth views: one that selects the
     * 3D-AVC parameter sets, NAL unit headers and predicted slice headers and the depth view output
     * ({@code tools/testdata/h264-3davc/make-stream.py}), and one coded by the 3DV-ATM encoder with every texture
     * coding tool of CABAC slices ({@code tools/testdata/h264-3davc/atm-streams.sh}).
     *
     * @return the workload
     */
    private static TrainingWorkload h264Avc3dDecode() throws MediaException, InterruptedException {
        var rounds = new ArrayList<TrainingRound>();
        for (var name : List.of("syntax", "atm-tools-texture-first")) {
            byte[] stream;
            try (var input = MpegWorkloads.class.getResourceAsStream("avc3d/" + name + ".264")) {
                stream = input.readAllBytes();
            } catch (java.io.IOException | NullPointerException exception) {
                throw new IllegalStateException("missing training stream avc3d/" + name, exception);
            }
            var packets = List.of(new Packet(1, stream, Packet.NO_TIMESTAMP, Packet.NO_TIMESTAMP, 0, true));
            rounds.add(VideoStreams.decodeRound(packets, new H264Decoder(VideoStreams.track(Codec.H264, null),
                    H264DecoderOptions.builder().allViews().depth(true).build())));
        }
        return TrainingWorkload.of("h264-3davc-decode", () -> VideoStreams.runAll(rounds));
    }

    /**
     * An H.264 SEI NAL unit (without start code) holding a film grain characteristics message for the
     * current picture: frequency filtering with additive blending, {@code log2_scale_factor} 3, two
     * intensity intervals per component with different cut frequencies.
     */
    private static final byte[] FILM_GRAIN_SEI = {
            0x06, 0x13, 0x28, 0x00, (byte) 0xF8, 0x0A, 0x00, 0x78, 0x03, (byte) 0xC0, 0x40, 0x63, (byte) 0xCF,
            (byte) 0xF8, 0x0C, (byte) 0x81, 0x01, 0x40, 0x14, 0x00, (byte) 0xFE, 0x05, 0x01, (byte) 0x83, 0x20,
            0x3F, (byte) 0xC0, 0x5A, 0x06, 0x0C, 0x02, (byte) 0x80, 0x1F, (byte) 0xC0, 0x50, 0x18, 0x31, 0x01,
            (byte) 0xFE, 0x0F, 0x02, (byte) 0x81, 0x48, (byte) 0x80
    };

    /**
     * Returns a workload that decodes a High profile H.264 stream of the file encoder whose pictures
     * carry a film grain characteristics SEI message, so the decoder renders the grain.
     *
     * @param threads the decoder threads
     * @return the workload
     */
    private static TrainingWorkload h264FilmGrainDecode(int threads)
            throws MediaException, InterruptedException {
        var encoder = new H264Encoder(WIDTH, HEIGHT, fileOptions(H264Profile.HIGH, H264EncoderSpeed.FASTEST, 2));
        var codecConfig = encoder.codecConfig().orElse(null);
        // an avcC record means length-prefixed NAL units of its length size, otherwise Annex B
        var lengthSize = codecConfig != null && codecConfig.length > 4 ? (codecConfig[4] & 3) + 1 : 0;
        var packets = new ArrayList<Packet>();
        for (var packet : VideoStreams.encodeAll(encoder, SyntheticVideo.natural(WIDTH, HEIGHT,
                VideoStreams.DECODED_FRAMES / 4))) {
            var prefix = new byte[(lengthSize == 0 ? 4 : lengthSize) + FILM_GRAIN_SEI.length];
            if (lengthSize == 0) {
                prefix[3] = 1;
            } else {
                for (var i = 0; i < lengthSize; i++) {
                    prefix[i] = (byte) (FILM_GRAIN_SEI.length >>> (8 * (lengthSize - 1 - i)));
                }
            }
            System.arraycopy(FILM_GRAIN_SEI, 0, prefix, prefix.length - FILM_GRAIN_SEI.length, FILM_GRAIN_SEI.length);
            var data = Arrays.copyOf(prefix, prefix.length + packet.data().length);
            System.arraycopy(packet.data(), 0, data, prefix.length, packet.data().length);
            packets.add(packet.withData(data));
        }
        var decoder = new H264Decoder(VideoStreams.track(Codec.H264, codecConfig),
                H264DecoderOptions.defaults().toBuilder().threads(threads).build());
        return VideoStreams.decode("h264-decode-film-grain-t" + threads, packets, decoder);
    }

    /**
     * Returns the H.264 file preset with the given profile, speed and threads, at 800 kbit/s.
     *
     * @param profile the profile the stream is coded in
     * @param speed the encoder speed preset
     * @param threads the encoder threads
     * @return the options
     */
    private static H264EncoderOptions fileOptions(H264Profile profile, H264EncoderSpeed speed, int threads) {
        return H264EncoderOptions.forFile().toBuilder()
                .timeBase(TIME_BASE)
                .profile(profile)
                .bitrate(BITRATE)
                .speed(speed)
                .threads(threads)
                .build();
    }

    /**
     * Returns a workload that encodes stereo music as 44.1 kHz AAC-LC at 128 kbit/s, one encoder
     * across rounds.
     *
     * @param seconds the music encoded per round, in seconds
     * @return the workload
     */
    private static TrainingWorkload aacEncode(double seconds) {
        var encoder = new AacEncoder(AacEncoderOptions.of(44100, ChannelLayout.STEREO, 128000));
        return AudioStreams.encode("aac-encode", SyntheticAudio.music(44100, seconds), ChannelLayout.STEREO, 44100, encoder);
    }

    /**
     * Returns a workload that encodes 7.1 music (channel configuration 12, its LFE element included) as
     * 48 kHz AAC-LC with 960-sample frames, whose transforms and band tables differ from those of
     * 1024-sample frames, one encoder across rounds.
     *
     * @param seconds the music encoded per round, in seconds
     * @return the workload
     */
    private static TrainingWorkload aacShortFrameSurroundEncode(double seconds) {
        var layout = ChannelLayout.SURROUND_7_1;
        var encoder = new AacEncoder(AacEncoderOptions.of(48000, layout, 512000).toBuilder().frameLength(960).build());
        var stereo = SyntheticAudio.music(48000, seconds);
        var planes = new float[layout.channels()][];
        for (var c = 0; c < planes.length; c++) {
            planes[c] = stereo[c % stereo.length];
        }
        return AudioStreams.encode("aac-960-surround-encode", planes, layout, 48000, encoder);
    }

    /**
     * Returns a workload that encodes 44.1 kHz stereo music as HE-AAC at 48 kbit/s or as HE-AAC v2 at 32 kbit/s, which
     * runs the encoder's QMF banks, spectral band replication and, for HE-AAC v2, parametric stereo, one encoder
     * across rounds.
     *
     * @param name the name of the workload
     * @param profile {@link AacProfile#HE} or {@link AacProfile#HE_V2}
     * @param seconds the music encoded per round, in seconds
     * @return the workload
     */
    private static TrainingWorkload aacHighEfficiencyEncode(String name, AacProfile profile, double seconds) {
        var encoder = new AacEncoder(AacEncoderOptions.builder().format(44100, ChannelLayout.STEREO)
                .bitrate(profile == AacProfile.HE ? 48000 : 32000).profile(profile).build());
        return AudioStreams.encode(name, SyntheticAudio.music(44100, seconds), ChannelLayout.STEREO, 44100, encoder);
    }

    /**
     * Returns a workload that decodes AAC: Low Complexity music at 44.1 kHz, or, when
     * {@code sbr} is set, HE-AAC (and, with {@code ps}, HE-AAC v2) of the same music at 44.1 kHz, which runs the
     * decoder's spectral band replication and parametric stereo stages.
     *
     * @param name    the name of the workload
     * @param sbr     whether the configuration announces spectral band replication
     * @param ps      whether the configuration announces parametric stereo, with a mono core
     * @param seconds the music decoded per round, in seconds
     * @return the workload
     */
    private static TrainingWorkload aacDecode(String name, boolean sbr, boolean ps, double seconds)
            throws MediaException, InterruptedException {
        var rate = 44100;
        var layout = ChannelLayout.STEREO;
        var options = !sbr ? AacEncoderOptions.of(rate, layout, 128000) : AacEncoderOptions.builder()
                .format(rate, layout).bitrate(ps ? 32000 : 48000).profile(ps ? AacProfile.HE_V2 : AacProfile.HE)
                .build();
        var encoder = new AacEncoder(options);
        var packets = AudioStreams.encodeAll(encoder, SyntheticAudio.music(rate, seconds), layout, rate);
        var track = AudioTrack.builder().id(1).codec(Codec.AAC).timeBase(new Rational(1, rate)).sampleRate(rate)
                .layout(layout).codecConfig(encoder.codecConfig().orElseThrow()).build();
        return AudioStreams.decode(name, packets, new AacDecoder(track));
    }

    /**
     * Returns a workload that encodes 48 kHz stereo music as AAC at a constant bitrate whose target changes every
     * second, one encoder across rounds.
     *
     * @param seconds the music encoded per round, in seconds
     * @return the workload
     */
    private static TrainingWorkload aacRetarget(double seconds) {
        var encoder = new AacEncoder(AacEncoderOptions.of(48000, ChannelLayout.STEREO, 128_000));
        return AudioStreams.encodeRetargeted("aac-encode-retarget", SyntheticAudio.music(48000, seconds),
                ChannelLayout.STEREO, 48000, encoder, 64_000, 160_000, 32_000, 128_000);
    }

    /**
     * Returns a workload that decodes the packets of {@link #aacDecode}, concealing every seventh as a lost one,
     * one decoder across rounds.
     *
     * @param name the name of the workload
     * @param sbr whether the configuration announces spectral band replication
     * @param seconds the music decoded per round, in seconds
     * @return the workload
     */
    private static TrainingWorkload aacLossyDecode(String name, boolean sbr, double seconds)
            throws MediaException, InterruptedException {
        var rate = sbr ? 22050 : 44100;
        var encoder = new AacEncoder(AacEncoderOptions.of(rate, ChannelLayout.STEREO, sbr ? 48000 : 128000));
        var packets = AudioStreams.encodeAll(encoder, SyntheticAudio.music(rate, seconds), ChannelLayout.STEREO, rate);
        var config = sbr ? new byte[]{0x2B, (byte) 0x92, 0x08, 0x00} : encoder.codecConfig().orElseThrow();
        var track = AudioTrack.builder().id(1).codec(Codec.AAC).timeBase(new Rational(1, rate)).sampleRate(rate)
                .layout(ChannelLayout.STEREO).codecConfig(config).build();
        var lossy = new ArrayList<Packet>();
        for (var packet : packets) {
            lossy.add(packet.withTiming(packet.pts(), packet.dts(), sbr ? 2 * packet.duration() : packet.duration()));
        }
        return AudioStreams.decodeLossy(name, lossy, new AacDecoder(track));
    }

    /**
     * Returns a workload that decodes AMR-NB speech in every mode, concealing every seventh frame as a lost one,
     * one decoder across rounds.
     *
     * @param seconds the speech coded per mode, in seconds
     * @return the workload
     */
    private static TrainingWorkload amrLossyDecode(double seconds)
            throws MediaException.Unsupported, InterruptedException {
        var speech = SyntheticAudio.speech(8000, seconds);
        var block = new AudioBuffer(ChannelLayout.MONO, 8000, 160);
        var encoder = new AmrEncoder(AmrEncoderOptions.narrowband());
        var packets = new ArrayList<Packet>();
        for (var mode : Arrays.stream(AmrMode.values()).filter(mode -> mode.codec() == Codec.AMR_NB).toList()) {
            encoder.setMode(mode);
            SyntheticAudio.feed(new float[][]{speech}, block, buffer -> Codecs.encode(encoder, buffer, packets::add));
        }
        Codecs.finish(encoder, packets::add);
        var track = AudioTrack.builder().id(1).codec(Codec.AMR_NB).timeBase(new Rational(1, 8000)).sampleRate(8000)
                .layout(ChannelLayout.MONO).build();
        return AudioStreams.decodeLossy("amr-nb-decode-loss", packets, new AmrDecoder(track));
    }

    /**
     * Returns a workload that decodes 48 kHz stereo AC-3, concealing every seventh access unit as a lost one, one
     * decoder across rounds.
     *
     * @param seconds the music decoded per round, in seconds
     * @return the workload
     */
    private static TrainingWorkload ac3LossyDecode(double seconds) throws InterruptedException {
        var encoder = new Ac3Encoder(Ac3EncoderOptions.of(48000, ChannelLayout.STEREO));
        var packets = AudioStreams.encodeAll(encoder, SyntheticAudio.music(48000, seconds), ChannelLayout.STEREO, 48000);
        encoder.close();
        var track = AudioTrack.builder().id(1).codec(Codec.AC3).timeBase(new Rational(1, 48000)).sampleRate(48000)
                .layout(ChannelLayout.STEREO).build();
        return AudioStreams.decodeLossy("ac3-decode-loss", packets, new Ac3Decoder(track));
    }

    /**
     * Returns a workload that decodes AAC carrying dynamic range control: the stereo packets of
     * {@link #aacDecode} (announced as HE-AAC when {@code sbr} is set, so the gains apply in the QMF
     * domain) with a fill element of two-band {@code dynamic_range_info} before each end marker, its
     * gains, interpolation scheme and program reference level changing from packet to packet, and,
     * in every other packet, a data stream element of ETSI TS 101 154 ancillary data whose heavy
     * compression is switched on in half of them.
     *
     * @param name the name of the workload
     * @param sbr whether the configuration announces spectral band replication
     * @param compression the compression the decoder applies, with scaled gains and a target level
     * @param seconds the music decoded per round, in seconds
     * @return the workload
     */
    private static TrainingWorkload aacDynamicRangeDecode(String name, boolean sbr, AacCompression compression,
                                                          double seconds) throws MediaException, InterruptedException {
        var rate = sbr ? 22050 : 44100;
        var encoder = new AacEncoder(AacEncoderOptions.of(rate, ChannelLayout.STEREO, sbr ? 48000 : 128000));
        var packets = AudioStreams.encodeAll(encoder, SyntheticAudio.music(rate, seconds), ChannelLayout.STEREO, rate);
        var withGains = new ArrayList<Packet>(packets.size());
        for (var i = 0; i < packets.size(); i++) {
            withGains.add(packets.get(i).withData(withDynamicRange(packets.get(i).data(), i)));
        }
        var config = sbr ? new byte[]{0x2B, (byte) 0x92, 0x08, 0x00} : encoder.codecConfig().orElseThrow();
        var track = AudioTrack.builder().id(1).codec(Codec.AAC).timeBase(new Rational(1, rate)).sampleRate(rate)
                .layout(ChannelLayout.STEREO).codecConfig(config).build();
        var options = AacDecoderOptions.builder().compression(compression).cutScale(0.5f).boostScale(0.75f)
                .targetLevel(96).build();
        return AudioStreams.decode(name, withGains, new AacDecoder(track, options));
    }

    /**
     * Inserts dynamic range control elements before the end marker of a raw data block.
     *
     * @param block the raw data block, ending with its end marker and zero padding
     * @param index the index of the block in the stream, which varies the gains
     * @return the block with the elements
     */
    private static byte[] withDynamicRange(byte[] block, int index) {
        var last = block.length - 1;
        while (block[last] == 0) {
            last--;
        }
        var end = 8 * last + 7 - Integer.numberOfTrailingZeros(block[last] & 0xFF) - 2;
        var bits = new PacketBits();
        for (var i = 0; i < end; i++) {
            bits.write(block[i >> 3] >> (7 - (i & 7)) & 1, 1);
        }
        bits.write(6, 3);
        bits.write(7, 4);
        bits.write(11, 4);
        bits.write(0b0011, 4);
        bits.write(1, 4);
        bits.write(index % 9, 4);
        bits.write(40, 8);
        bits.write(255, 8);
        bits.write(80 + index % 40, 7);
        bits.write(0, 1);
        bits.write(1, 1);
        bits.write(index % 48, 7);
        bits.write(0, 1);
        bits.write(index * 7 % 30, 7);
        if (index % 2 == 0) {
            bits.write(4, 3);
            bits.write(0, 4);
            bits.write(0, 1);
            bits.write(5, 8);
            bits.write(0xBC, 8);
            bits.write(0xC0, 8);
            bits.write(0x04, 8);
            bits.write(index % 4 == 0 ? 1 : 0, 8);
            bits.write(index % 4 == 0 ? 0x80 + index % 16 : 0, 8);
        }
        bits.write(7, 3);
        return bits.toByteArray();
    }

    /**
     * Collects the bits of a synthetic packet, most significant bit first.
     */
    private static final class PacketBits {
        /**
         * The bytes written so far.
         */
        private final ByteArrayOutputStream bytes = new ByteArrayOutputStream();

        /**
         * The pending bits, in the low {@link #count} bits.
         */
        private long pending;

        /**
         * The number of pending bits, below 8 between calls.
         */
        private int count;

        /**
         * Appends the low bits of a value.
         *
         * @param value the value, of which only the low {@code width} bits are written
         * @param width the number of bits, from 1 to 48
         */
        void write(long value, int width) {
            pending = pending << width | value & ((1L << width) - 1);
            count += width;
            while (count >= 8) {
                count -= 8;
                bytes.write((int) (pending >>> count));
            }
        }

        /**
         * {@return the bytes written, the last one padded with zero bits}
         */
        byte[] toByteArray() {
            if (count > 0) {
                write(0, 8 - count);
            }
            return bytes.toByteArray();
        }
    }

    /**
     * Returns a workload that encodes stereo music as 48 kHz AC-3 at 192 kbit/s with the full bit
     * allocation search and decodes every frame back, one encoder and one decoder across rounds.
     *
     * @param seconds the music coded per round, in seconds
     * @return the workload
     */
    private static TrainingWorkload ac3(double seconds) {
        var music = SyntheticAudio.music(48000, seconds);
        var encoder = new Ac3Encoder(Ac3EncoderOptions.of(48000, ChannelLayout.STEREO).toBuilder().bitrate(192000)
                .build());
        var decoder = new Ac3Decoder(AudioStreams.track(Codec.AC3, 48000, ChannelLayout.STEREO, null));
        var block = new AudioBuffer(ChannelLayout.STEREO, 48000, AudioStreams.BLOCK_FRAMES);
        Consumer<AudioBuffer> decoded = AudioStreams::consume;
        CheckedConsumer<Packet, Exception> output = packet -> Codecs.decode(decoder, packet, decoded);
        return TrainingWorkload.of("ac3", () -> SyntheticAudio.feed(music, block, buffer -> Codecs.encode(encoder,
                buffer, output)));
    }

    /**
     * Returns a workload that encodes stereo music as 48 kHz AC-3 at 192 kbit/s with the faster
     * bit allocation search of the real-time preset, one encoder across rounds.
     *
     * @param seconds the music encoded per round, in seconds
     * @return the workload
     */
    private static TrainingWorkload ac3Realtime(double seconds) {
        var encoder = new Ac3Encoder(Ac3EncoderOptions.forRealtime().toBuilder().bitrate(192000).build());
        return AudioStreams.encode("ac3-encode-rt", SyntheticAudio.music(48000, seconds), ChannelLayout.STEREO, 48000,
                encoder);
    }

    /**
     * Returns a workload that encodes stereo music as 48 kHz E-AC-3 at 128 kbit/s, with spectral
     * extension, and decodes every frame back, one encoder and one decoder across rounds.
     *
     * @param name    the name of the workload
     * @param options the encoder settings: the one-block frames of the real-time preset or the
     *                six-block frames of the defaults
     * @param seconds the music coded per round, in seconds
     * @return the workload
     */
    private static TrainingWorkload eac3(String name, Eac3EncoderOptions options, double seconds) {
        var music = SyntheticAudio.music(48000, seconds);
        var encoder = new Eac3Encoder(options.toBuilder().bitrate(128000).build());
        var decoder = new Ac3Decoder(AudioStreams.track(Codec.EAC3, 48000, ChannelLayout.STEREO, null));
        var block = new AudioBuffer(ChannelLayout.STEREO, 48000, AudioStreams.BLOCK_FRAMES);
        Consumer<AudioBuffer> decoded = AudioStreams::consume;
        CheckedConsumer<Packet, Exception> output = packet -> Codecs.decode(decoder, packet, decoded);
        return TrainingWorkload.of(name, () -> SyntheticAudio.feed(music, block, buffer -> Codecs.encode(encoder,
                buffer, output)));
    }

    /**
     * Returns a workload that encodes stereo music as 48 kHz E-AC-3 of three-block frames with
     * transient pre-noise processing, and decodes it with the output held back for that processing,
     * flushing the decoder at the end of every round; one encoder and one decoder across rounds.
     *
     * @param seconds the music coded per round, in seconds
     * @return the workload
     */
    private static TrainingWorkload eac3Holdback(double seconds) {
        var music = SyntheticAudio.music(48000, seconds);
        var encoder = new Eac3Encoder(Eac3EncoderOptions.defaults().toBuilder().bitrate(96000).blocksPerFrame(3)
                .preNoiseProcessing(true).build());
        var decoder = new Ac3Decoder(AudioStreams.track(Codec.EAC3, 48000, ChannelLayout.STEREO, null),
                Ac3DecoderOptions.builder().preNoiseHoldback(true).build());
        var block = new AudioBuffer(ChannelLayout.STEREO, 48000, AudioStreams.BLOCK_FRAMES);
        Consumer<AudioBuffer> decoded = AudioStreams::consume;
        CheckedConsumer<Packet, Exception> output = packet -> Codecs.decode(decoder, packet, decoded);
        return TrainingWorkload.of("eac3-tpnp-holdback", () -> {
            SyntheticAudio.feed(music, block, buffer -> Codecs.encode(encoder, buffer, output));
            Codecs.finish(decoder, decoded);
        });
    }

    /**
     * Returns a workload that reads the AC-3 and E-AC-3 IEC 61937 bursts of two WAVE files, every
     * access unit and then those after a seek to the middle, from frames the encoders code once.
     *
     * @param seconds the music coded in each file, in seconds
     * @return the workload
     */
    private static TrainingWorkload iec61937(double seconds) throws InterruptedException {
        var music = SyntheticAudio.music(48000, seconds);
        var ac3 = new ArrayList<Packet>();
        var ac3Encoder = new Ac3Encoder(Ac3EncoderOptions.of(48000, ChannelLayout.STEREO).toBuilder().bitrate(192000)
                .build());
        SyntheticAudio.feed(music, new AudioBuffer(ChannelLayout.STEREO, 48000, AudioStreams.BLOCK_FRAMES),
                buffer -> Codecs.encode(ac3Encoder, buffer, ac3::add));
        Codecs.finish(ac3Encoder, ac3::add);
        var eac3 = new ArrayList<Packet>();
        var eac3Encoder = new Eac3Encoder(Eac3EncoderOptions.defaults().toBuilder().bitrate(128000).build());
        SyntheticAudio.feed(music, new AudioBuffer(ChannelLayout.STEREO, 48000, AudioStreams.BLOCK_FRAMES),
                buffer -> Codecs.encode(eac3Encoder, buffer, eac3::add));
        Codecs.finish(eac3Encoder, eac3::add);
        var files = List.of(burstWave(ac3, 1, 6144, 48000), burstWave(eac3, 21, 24576, 192000));
        var middle = (long) (seconds * 500_000);
        return TrainingWorkload.of("iec61937-wav", () -> {
            for (var file : files) {
                try (var demuxer = new WavDemuxer(MediaSource.of(file))) {
                    for (var packet = demuxer.read(); packet != null; packet = demuxer.read()) {
                        Blackhole.consume(packet.size());
                    }
                    demuxer.seek(middle);
                    for (var packet = demuxer.read(); packet != null; packet = demuxer.read()) {
                        Blackhole.consume(packet.pts());
                    }
                }
            }
        });
    }

    /**
     * Returns a workload that reads the raw data blocks of AAC in two WAVE files, unframed (each block's end
     * found by walking its syntax) and in IEC 61937 bursts of ADTS frames, every block and then those after a
     * seek to the middle, from blocks the encoder codes once.
     *
     * @param seconds the music coded in each file, in seconds
     * @return the workload
     */
    private static TrainingWorkload aacWave(double seconds) throws InterruptedException {
        var encoder = new AacEncoder(AacEncoderOptions.of(48000, ChannelLayout.STEREO, 128000));
        var packets = AudioStreams.encodeAll(encoder, SyntheticAudio.music(48000, seconds), ChannelLayout.STEREO, 48000);
        var config = encoder.codecConfig().orElseThrow();
        var raw = new ByteArrayOutputStream();
        var adts = new ArrayList<Packet>();
        for (var packet : packets) {
            raw.writeBytes(packet.data());
            var length = packet.size() + 7;
            var frame = new byte[length];
            // an ADTS header of MPEG-4 AAC LC, 48 kHz, stereo, without CRC
            frame[0] = (byte) 0xFF;
            frame[1] = (byte) 0xF1;
            frame[2] = 0x4C;
            frame[3] = (byte) (0x80 | length >> 11);
            frame[4] = (byte) (length >> 3);
            frame[5] = (byte) ((length & 7) << 5 | 0x1F);
            frame[6] = (byte) 0xFC;
            System.arraycopy(packet.data(), 0, frame, 7, packet.size());
            adts.add(new Packet(packet.trackId(), frame, packet.pts(), packet.dts(), packet.duration(), true));
        }
        var data = raw.toByteArray();
        var format = ByteBuffer.allocate(18 + config.length).order(ByteOrder.LITTLE_ENDIAN).putShort((short) 0x00FF)
                .putShort((short) 2).putInt(48000).putInt(16000).putShort((short) 1).putShort((short) 16)
                .putShort((short) config.length).put(config).array();
        var header = ByteBuffer.allocate(20 + format.length + 8).order(ByteOrder.LITTLE_ENDIAN);
        header.put(new byte[]{'R', 'I', 'F', 'F'}).putInt(12 + format.length + 8 + data.length)
                .put(new byte[]{'W', 'A', 'V', 'E'}).put(new byte[]{'f', 'm', 't', ' '}).putInt(format.length).put(format)
                .put(new byte[]{'d', 'a', 't', 'a'}).putInt(data.length);
        var unframed = new ByteArrayOutputStream();
        unframed.writeBytes(header.array());
        unframed.writeBytes(data);
        var files = List.of(unframed.toByteArray(), burstWave(adts, 7, 4096, 48000));
        var middle = (long) (seconds * 500_000);
        return TrainingWorkload.of("aac-wav", () -> {
            for (var file : files) {
                try (var demuxer = new WavDemuxer(MediaSource.of(file))) {
                    for (var packet = demuxer.read(); packet != null; packet = demuxer.read()) {
                        Blackhole.consume(packet.size());
                    }
                    demuxer.seek(middle);
                    for (var packet = demuxer.read(); packet != null; packet = demuxer.read()) {
                        Blackhole.consume(packet.pts());
                    }
                }
            }
        });
    }

    /**
     * Returns a 16-bit stereo WAVE file whose samples carry one IEC 61937 burst per frame.
     *
     * @param frames the AC-3, E-AC-3 or ADTS frames
     * @param type the IEC 61937 data type, 1 for AC-3, 7 for AAC and 21 for E-AC-3
     * @param period the repetition period, in bytes
     * @param rate the sampling rate of the samples
     * @return the file
     */
    private static byte[] burstWave(List<Packet> frames, int type, int period, int rate) {
        var data = ByteBuffer.allocate(frames.size() * period).order(ByteOrder.LITTLE_ENDIAN);
        for (var index = 0; index < frames.size(); index++) {
            var frame = frames.get(index).data();
            data.position(index * period);
            data.putShort((short) 0xF872).putShort((short) 0x4E1F).putShort((short) type)
                    .putShort((short) (type == 21 ? frame.length : frame.length * 8));
            for (var offset = 0; offset < frame.length; offset += 2) {
                data.put(offset + 1 < frame.length ? frame[offset + 1] : 0).put(frame[offset]);
            }
        }
        var header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN);
        header.put(new byte[]{'R', 'I', 'F', 'F'}).putInt(36 + data.capacity()).put(new byte[]{'W', 'A', 'V', 'E'})
                .put(new byte[]{'f', 'm', 't', ' '}).putInt(16).putShort((short) 1).putShort((short) 2).putInt(rate)
                .putInt(rate * 4).putShort((short) 4).putShort((short) 16)
                .put(new byte[]{'d', 'a', 't', 'a'}).putInt(data.capacity());
        var file = new ByteArrayOutputStream(44 + data.capacity());
        file.writeBytes(header.array());
        file.writeBytes(data.array());
        return file.toByteArray();
    }

    /**
     * Returns a workload that encodes speech as AMR, switching the mode every round through the
     * codec's modes in turn.
     *
     * @param name    the name of the workload
     * @param codec   the codec, {@link Codec#AMR_NB} or {@link Codec#AMR_WB}
     * @param seconds the speech encoded per round, in seconds
     * @return the workload
     */
    private static TrainingWorkload amrEncode(String name, Codec codec, double seconds) {
        var wide = codec == Codec.AMR_WB;
        var rate = wide ? 16000 : 8000;
        var speech = new float[][]{SyntheticAudio.speech(rate, seconds)};
        var block = new AudioBuffer(ChannelLayout.MONO, rate, wide ? 320 : 160);
        var encoder = new AmrEncoder(wide ? AmrEncoderOptions.wideband() : AmrEncoderOptions.narrowband());
        var modes = Arrays.stream(AmrMode.values()).filter(mode -> mode.codec() == codec).toList();
        int[] round = {0};
        CheckedConsumer<Packet, MediaException> output = packet -> Blackhole.consume(packet.size());
        return TrainingWorkload.of(name, () -> {
            encoder.setMode(modes.get(modes.size() - 1 - round[0]++ % modes.size()));
            SyntheticAudio.feed(speech, block, buffer -> Codecs.encode(encoder, buffer, output));
        });
    }

    /**
     * Returns a workload that encodes speech as AMR-NB with discontinuous transmission, alternating
     * the two voice activity detectors between rounds and switching the mode every second round.
     *
     * @param seconds the speech encoded per round, in seconds
     * @return the workload
     */
    private static TrainingWorkload amrDtxEncode(double seconds) {
        var speech = new float[][]{SyntheticAudio.speech(8000, seconds)};
        var block = new AudioBuffer(ChannelLayout.MONO, 8000, 160);
        var encoders = new AmrEncoder[2];
        for (var vad : AmrVad.values()) {
            encoders[vad.ordinal()] = new AmrEncoder(AmrEncoderOptions.builder().dtx(true).vad(vad).build());
        }
        var modes = Arrays.stream(AmrMode.values()).filter(mode -> mode.codec() == Codec.AMR_NB).toList();
        int[] round = {0};
        CheckedConsumer<Packet, MediaException> output = packet -> Blackhole.consume(packet.size());
        return TrainingWorkload.of("amr-nb-dtx-encode", () -> {
            var encoder = encoders[round[0] % encoders.length];
            encoder.setMode(modes.get(round[0]++ / encoders.length % modes.size()));
            SyntheticAudio.feed(speech, block, buffer -> Codecs.encode(encoder, buffer, output));
        });
    }

    /**
     * Returns a workload that decodes AMR speech coded in every mode of the codec in turn, one
     * decoder across rounds.
     *
     * @param name    the name of the workload
     * @param codec   the codec, {@link Codec#AMR_NB} or {@link Codec#AMR_WB}
     * @param seconds the speech decoded per round, in seconds
     * @return the workload
     */
    private static TrainingWorkload amrDecode(String name, Codec codec, double seconds)
            throws MediaException.Unsupported, InterruptedException {
        var wide = codec == Codec.AMR_WB;
        var rate = wide ? 16000 : 8000;
        var speech = SyntheticAudio.speech(rate, seconds);
        var block = new AudioBuffer(ChannelLayout.MONO, rate, wide ? 320 : 160);
        var encoder = new AmrEncoder(wide ? AmrEncoderOptions.wideband() : AmrEncoderOptions.narrowband());
        var modes = Arrays.stream(AmrMode.values()).filter(mode -> mode.codec() == codec).toList();
        var packets = new ArrayList<Packet>();
        for (var mode : modes) {
            encoder.setMode(mode);
            SyntheticAudio.feed(new float[][]{speech}, block, buffer -> Codecs.encode(encoder, buffer, packets::add));
        }
        Codecs.finish(encoder, packets::add);
        var track = AudioTrack.builder().id(1).codec(codec).timeBase(new Rational(1, rate)).sampleRate(rate)
                .layout(ChannelLayout.MONO).build();
        return AudioStreams.decode(name, packets, new AmrDecoder(track));
    }
}
