package com.github.auties00.smalt.mpeg.fuzz;

import com.code_intelligence.jazzer.junit.FuzzTest;
import com.github.auties00.smalt.MediaLimits;
import com.github.auties00.smalt.audio.AudioBuffer;
import com.github.auties00.smalt.audio.ChannelLayout;
import com.github.auties00.smalt.audio.Speaker;
import com.github.auties00.smalt.audio.aac.AacDecoder;
import com.github.auties00.smalt.audio.aac.AacCompression;
import com.github.auties00.smalt.audio.aac.AacDecoderOptions;
import com.github.auties00.smalt.audio.aac.AacDownmix;
import com.github.auties00.smalt.audio.aac.AacDrcEffect;
import com.github.auties00.smalt.audio.ac3.Ac3Decoder;
import com.github.auties00.smalt.audio.ac3.Ac3DecoderOptions;
import com.github.auties00.smalt.audio.ac3.Ac3Downmix;
import com.github.auties00.smalt.audio.ac3.Ac3ObjectAudio;
import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.image.AuxiliaryImage;
import com.github.auties00.smalt.image.ChromaFormat;
import com.github.auties00.smalt.image.ColorInfo;
import com.github.auties00.smalt.image.DecodedImage;
import com.github.auties00.smalt.image.ImageDecoderOptions;
import com.github.auties00.smalt.image.ImageFormat;
import com.github.auties00.smalt.image.YuvPicture;
import com.github.auties00.smalt.image.gainmap.GainMap;
import com.github.auties00.smalt.image.heic.HeicDecoder;
import com.github.auties00.smalt.io.MediaSource;
import com.github.auties00.smalt.testkit.Codecs;
import com.github.auties00.smalt.testkit.Throwing;
import com.github.auties00.smalt.testkit.fuzz.Fuzz;
import com.github.auties00.smalt.testkit.fuzz.FuzzGainMaps;
import com.github.auties00.smalt.testkit.fuzz.FuzzMedia;
import com.github.auties00.smalt.testkit.fuzz.FuzzPackets;
import com.github.auties00.smalt.testkit.fuzz.FuzzRun;
import com.github.auties00.smalt.track.AudioTrack;
import com.github.auties00.smalt.track.Codec;
import com.github.auties00.smalt.track.Packet;
import com.github.auties00.smalt.track.Rational;
import com.github.auties00.smalt.track.VideoTrack;
import com.github.auties00.smalt.video.VideoFrame;
import com.github.auties00.smalt.video.h264.H264Decoder;
import com.github.auties00.smalt.video.h264.H264DecoderOptions;
import com.github.auties00.smalt.video.h264.H264StreamInfo;
import com.github.auties00.smalt.video.h264.encoder.H264Encoder;
import com.github.auties00.smalt.video.h264.encoder.H264EncoderOptions;
import com.github.auties00.smalt.video.h264.encoder.H264FirstPassStats;
import com.github.auties00.smalt.video.hevc.HevcDecoder;
import com.github.auties00.smalt.video.hevc.HevcDecoderOptions;

import java.io.IOException;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.function.Consumer;

/**
 * Fuzz targets of the video and audio decoders of this module, fed streams in the
 * {@link com.github.auties00.smalt.testkit.fuzz.FuzzPackets} format (see {@link FuzzMedia#video} and
 * {@link FuzzMedia#audio}), among them the HEVC decoder decoding the layers of an output layer set, of the HEIC
 * image decoder (see {@link FuzzMedia#image}), of the MPEG-4 Part 2 and H.263 elementary stream reader, of the
 * MPEG-4 Part 2 decoder decoding the two layers of a scalable object (see {@link #mpeg4Layers}), of the H.264
 * parameter set parser, of the H.264 decoder decoding every layer of a stream (see {@link #h264Layers}) and of the
 * AAC decoder decoding the layers of a scalable object from several elementary streams (see {@link #aacScalable})
 * or over a CELP core (see {@link #aacCelpCore}) or a downmix with a separate MPEG Surround elementary stream (see
 * {@link #aacSurround}), of the CELP decoder
 * decoding the layers and categories of an object from several elementary streams (see {@link #celpLayers}), of the
 * TwinVQ decoder likewise (see {@link #twinVqLayers}) and under scalable AAC layers (see {@link #aacTwinVqCore}), of the
 * HVXC decoder likewise, with its delay, speed and pitch options (see {@link #hvxcLayers}), and of
 * the H.264 first pass statistics (see {@link #h264FirstPassStats}).
 */
class MpegFuzzTest {
    /** The packets of an elementary stream that are decoded after it is split. */
    private static final int DECODED_PACKETS = 8;

    @FuzzTest
    void h264(byte[] data) throws Exception {
        FuzzMedia.video(Codec.H264, data);
    }

    /**
     * Decodes an H.264 stream in the {@link FuzzPackets} format at its highest scalable layer, with every view and
     * the alpha of auxiliary pictures; options bit 0 asks for low-delay decoding, bit 1 for the depth views and bit 2
     * for the enhanced resolution of frame-compatible stereo. A packet the decoder rejects is skipped and decoding
     * goes on with the next one.
     */
    @FuzzTest
    void h264Layers(byte[] data) throws Exception {
        var run = Fuzz.start("h264Layers");
        var input = FuzzPackets.parse(data, FuzzPackets.VIDEO_FIELDS);
        var options = H264DecoderOptions.builder()
                .limits(Fuzz.LIMITS)
                .realtime((input.header().options() & 1) != 0)
                .highestLayer()
                .allViews()
                .depth((input.header().options() & 2) != 0)
                .enhancedResolution((input.header().options() & 4) != 0)
                .build();
        var track = VideoTrack.builder().id(1).codec(Codec.H264).timeBase(new Rational(1, 90_000)).build();
        var decoder = run.value("open", () -> new H264Decoder(track, options));
        if (decoder.isEmpty()) {
            return;
        }
        Throwing.Consumer<VideoFrame> sink = frame -> {
            var picture = frame.picture();
            if (picture.width() <= 0 || picture.height() <= 0) {
                throw new IllegalStateException("decoded an empty picture " + picture.width() + "x" + picture.height());
            }
            frame.sideData().layer();
            picture.hasAlpha();
            run.output();
        };
        try (var opened = decoder.get()) {
            for (var index = 0; index < input.packets().size(); index++) {
                var part = input.packets().get(index);
                var pts = index * 3000L;
                var packet = new Packet(1, part.data(), pts, pts, 3000, part.keyframe() || index == 0);
                run.step("packet " + index, () -> Codecs.decode(opened, packet, sink));
            }
            run.step("flush", () -> Codecs.finish(opened, sink));
        }
    }

    @FuzzTest
    void hevc(byte[] data) throws Exception {
        FuzzMedia.video(Codec.HEVC, data);
    }

    /**
     * Decodes HEVC streams with the layers of an output layer set: bit 0 of the options asks for high-bit-depth
     * output, bits 1 to 3 give the output layer set index (7 for the last one) and bit 4 leaves the alpha layers
     * undecoded.
     */
    @FuzzTest
    void hevcLayers(byte[] data) throws Exception {
        FuzzMedia.video(Codec.HEVC, "hevcLayers", data, (track, options) -> {
            var builder = HevcDecoderOptions.builder()
                    .limits(Fuzz.LIMITS)
                    .threads(1)
                    .highBitDepth((options & 1) != 0)
                    .alpha((options & 16) == 0);
            var outputLayerSet = (options >> 1) & 7;
            if (outputLayerSet == 7) {
                builder.lastOutputLayerSet();
            } else {
                builder.outputLayerSet(outputLayerSet);
            }
            return new HevcDecoder(track, builder.build());
        });
    }

    @FuzzTest
    void aac(byte[] data) throws Exception {
        FuzzMedia.audio(Codec.AAC, data);
    }

    /**
     * Decodes an AAC stream through its metadata: the {@link FuzzPackets} input holds one stream, each packet one
     * access unit; bits 0 and 1 of the options pick the downmix (none, mono, stereo), bit 2 the heavy instead of the
     * light compression, bit 3 a target level of -24 LKFS and bits 4 to 7 the MPEG-D DRC effect.
     */
    @FuzzTest
    void aacMetadata(byte[] data) throws Exception {
        var run = Fuzz.start("aacMetadata");
        var input = FuzzPackets.parse(data, FuzzPackets.AUDIO_FIELDS);
        var config = input.header().config().orElse(new byte[0]);
        var flags = input.header().options();
        var effects = AacDrcEffect.values();
        var builder = AacDecoderOptions.builder().limits(Fuzz.LIMITS)
                .downmix(AacDownmix.values()[Math.min(flags & 3, 2)])
                .compression((flags & 4) != 0 ? AacCompression.HEAVY : AacCompression.LIGHT)
                .drcEffect(effects[(flags >> 4 & 15) % effects.length]);
        if ((flags & 8) != 0) {
            builder.targetLevel(96);
        }
        var track = AudioTrack.builder().id(1).codec(Codec.AAC).timeBase(new Rational(1, 48_000)).codecConfig(config)
                .build();
        var options = builder.build();
        var decoder = run.value("open", () -> new AacDecoder(track, options));
        if (decoder.isEmpty()) {
            return;
        }
        Throwing.Consumer<AudioBuffer> sink = buffer -> {
            for (var channel = 0; channel < buffer.channels(); channel++) {
                var plane = buffer.plane(channel);
                for (var i = 0; i < buffer.frames(); i++) {
                    if (!Float.isFinite(plane[i])) {
                        throw new IllegalStateException("decoded a non-finite sample");
                    }
                }
            }
            run.output();
        };
        try (var opened = decoder.get()) {
            for (var index = 0; index < input.packets().size(); index++) {
                var packet = new Packet(1, input.packets().get(index).data(), index * 1024L, index * 1024L, 1024,
                        true);
                run.step("packet " + index, () -> Codecs.decode(opened, packet, sink));
            }
            run.step("flush", () -> Codecs.finish(opened, sink));
        }
    }

    @FuzzTest
    void amrNb(byte[] data) throws Exception {
        FuzzMedia.audio(Codec.AMR_NB, data);
    }

    @FuzzTest
    void amrWb(byte[] data) throws Exception {
        FuzzMedia.audio(Codec.AMR_WB, data);
    }

    @FuzzTest
    void ac3(byte[] data) throws Exception {
        FuzzMedia.audio(Codec.AC3, data);
    }

    @FuzzTest
    void eac3(byte[] data) throws Exception {
        FuzzMedia.audio(Codec.EAC3, data);
    }

    /**
     * Decodes an E-AC-3 stream in the {@link FuzzPackets} format twice, with its output held back for the transient
     * pre-noise processing and without, conceals every fifth packet lost in both, and checks that the two decodes
     * accept the same packets and emit the same number of samples once flushed. The options byte, modulo the number
     * of {@link Ac3Downmix} constants, chooses the downmix.
     */
    @FuzzTest
    void eac3Holdback(byte[] data) throws Exception {
        var run = Fuzz.start("eac3Holdback");
        var input = FuzzPackets.parse(data, FuzzPackets.AUDIO_FIELDS);
        var downmixes = Ac3Downmix.values();
        var plainOptions = Ac3DecoderOptions.builder().limits(Fuzz.LIMITS)
                .downmix(downmixes[Math.floorMod(input.header().options(), downmixes.length)]).build();
        var heldOptions = plainOptions.toBuilder().preNoiseHoldback(true).build();
        var track = AudioTrack.builder().id(1).codec(Codec.EAC3).timeBase(new Rational(1, 48000)).sampleRate(48000)
                .build();
        try (var held = new Ac3Decoder(track, heldOptions); var plain = new Ac3Decoder(track, plainOptions)) {
            if (held.delay() != 512 || plain.delay() != 0) {
                throw new IllegalStateException("delays " + held.delay() + " and " + plain.delay());
            }
            var counts = new long[2];
            Throwing.Consumer<AudioBuffer> heldSink = buffer -> counts[0] += checked(run, buffer);
            Throwing.Consumer<AudioBuffer> plainSink = buffer -> counts[1] += checked(run, buffer);
            for (var index = 0; index < input.packets().size(); index++) {
                var part = input.packets().get(index);
                var packet = new Packet(1, part.data(), index * 1536L, index * 1536L, 1536, true);
                boolean accepted;
                boolean plainAccepted;
                if (index % 5 == 4) {
                    var span = 1 + Math.floorMod(part.data().length * 37 + index, 4096);
                    accepted = run.step("conceal " + index, () -> Codecs.conceal(held, span, heldSink));
                    plainAccepted = run.step("plain conceal " + index, () -> Codecs.conceal(plain, span, plainSink));
                } else {
                    accepted = run.step("packet " + index, () -> Codecs.decode(held, packet, heldSink));
                    plainAccepted = run.step("plain packet " + index, () -> Codecs.decode(plain, packet, plainSink));
                }
                if (accepted != plainAccepted) {
                    throw new IllegalStateException("packet " + index + " accepted " + accepted + " held back and "
                            + plainAccepted + " plain");
                }
            }
            run.step("flush", () -> Codecs.finish(held, heldSink));
            run.step("plain flush", () -> Codecs.finish(plain, plainSink));
            if (counts[0] != counts[1]) {
                throw new IllegalStateException("held back decode emitted " + counts[0] + " samples, plain " + counts[1]);
            }
        }
    }

    /**
     * Decodes an E-AC-3 stream in the {@link FuzzPackets} format with its object audio reconstructed and once with
     * the channel bed, conceals every fifth packet lost in both, and checks that the two decodes accept the same
     * packets and emit the same number of samples once flushed. Bit 0 of the options byte chooses between the object
     * essences and a rendering, bits 1 and 2 the layout rendered onto (7.1.4, 5.1, stereo or 9.1.6).
     */
    @FuzzTest
    void eac3Objects(byte[] data) throws Exception {
        var run = Fuzz.start("eac3Objects");
        var input = FuzzPackets.parse(data, FuzzPackets.AUDIO_FIELDS);
        var options = input.header().options();
        var layouts = List.of(Ac3DecoderOptions.defaults().objectLayout(), ChannelLayout.SURROUND_5_1,
                ChannelLayout.STEREO, new ChannelLayout(List.of(Speaker.FRONT_LEFT, Speaker.FRONT_RIGHT,
                        Speaker.FRONT_CENTER, Speaker.LOW_FREQUENCY, Speaker.BACK_LEFT, Speaker.BACK_RIGHT,
                        Speaker.SIDE_LEFT, Speaker.SIDE_RIGHT, Speaker.WIDE_LEFT, Speaker.WIDE_RIGHT,
                        Speaker.TOP_FRONT_LEFT, Speaker.TOP_FRONT_RIGHT, Speaker.TOP_SIDE_LEFT,
                        Speaker.TOP_SIDE_RIGHT, Speaker.TOP_BACK_LEFT, Speaker.TOP_BACK_RIGHT)));
        var bedOptions = Ac3DecoderOptions.builder().limits(Fuzz.LIMITS).build();
        var objectOptions = bedOptions.toBuilder()
                .objectAudio((options & 1) != 0 ? Ac3ObjectAudio.RENDERED : Ac3ObjectAudio.OBJECTS)
                .objectLayout(layouts.get((options >> 1) & 3)).build();
        var track = AudioTrack.builder().id(1).codec(Codec.EAC3).timeBase(new Rational(1, 48000)).sampleRate(48000)
                .build();
        try (var objects = new Ac3Decoder(track, objectOptions); var bed = new Ac3Decoder(track, bedOptions)) {
            var counts = new long[2];
            Throwing.Consumer<AudioBuffer> objectSink = buffer -> counts[0] += checked(run, buffer);
            Throwing.Consumer<AudioBuffer> bedSink = buffer -> counts[1] += checked(run, buffer);
            for (var index = 0; index < input.packets().size(); index++) {
                var part = input.packets().get(index);
                var packet = new Packet(1, part.data(), index * 1536L, index * 1536L, 1536, true);
                boolean accepted;
                boolean bedAccepted;
                if (index % 5 == 4) {
                    var span = 1 + Math.floorMod(part.data().length * 37 + index, 4096);
                    accepted = run.step("conceal " + index, () -> Codecs.conceal(objects, span, objectSink));
                    bedAccepted = run.step("bed conceal " + index, () -> Codecs.conceal(bed, span, bedSink));
                } else {
                    accepted = run.step("packet " + index, () -> Codecs.decode(objects, packet, objectSink));
                    bedAccepted = run.step("bed packet " + index, () -> Codecs.decode(bed, packet, bedSink));
                }
                if (accepted != bedAccepted) {
                    if (!accepted) {
                        // a refusal of the object decoder alone: intermediate spatial format objects
                        return;
                    }
                    throw new IllegalStateException("packet " + index + " accepted with objects only");
                }
            }
            run.step("flush", () -> Codecs.finish(objects, objectSink));
            run.step("bed flush", () -> Codecs.finish(bed, bedSink));
            if (counts[0] != counts[1]) {
                throw new IllegalStateException("object decode emitted " + counts[0] + " samples, bed " + counts[1]);
            }
        }
    }

    /**
     * Checks an audio buffer as the shared audio driver does and returns its frame count.
     *
     * @param run the run
     * @param buffer the buffer
     * @return the samples per channel
     */
    private static int checked(FuzzRun run, AudioBuffer buffer) {
        var frames = buffer.frames();
        if (frames < 0 || frames > buffer.capacity() || buffer.channels() != buffer.layout().channels()) {
            throw new IllegalStateException("audio buffer of " + frames + " frames, " + buffer.channels() + " planes");
        }
        run.output();
        return frames;
    }

    @FuzzTest
    void heic(byte[] data) throws Exception {
        FuzzMedia.image(ImageFormat.HEIC, data);
    }

    @FuzzTest
    void h264Info(byte[] data) throws Exception {
        var run = Fuzz.start("h264Info");
        run.value("probe", () -> H264StreamInfo.probe(data)).ifPresent(info -> {
            info.profileIdc();
            info.constraintFlags();
            info.levelIdc();
            info.level();
            info.isConstrainedBaseline();
            info.profileName();
            info.chromaFormat();
            info.bitDepthLuma();
            info.bitDepthChroma();
            info.transformBypass();
            info.separateColorPlanes();
            info.frameMbsOnly();
            info.mbAdaptiveFrameField();
            info.maxNumRefFrames();
            info.nalLengthSize();
            info.frameRate();
            info.sampleAspectRatio();
            info.color();
            info.decoderSupported();
            info.toString();
            if (info.codedWidth() % 16 != 0 || info.codedHeight() % 16 != 0 || info.width() <= 0
                    || info.height() <= 0 || info.width() > info.codedWidth() || info.height() > info.codedHeight()) {
                throw new AssertionError("inconsistent frame size: " + info);
            }
            run.output();
        });
    }

    @FuzzTest
    void heicGainMap(byte[] data) throws Exception {
        FuzzGainMaps.run("heicGainMap", data, new FuzzGainMaps.Decoder() {
            @Override
            public DecodedImage decode(MediaSource source, ImageDecoderOptions options) throws IOException,
                    MediaException, InterruptedException {
                return HeicDecoder.decode(source, options);
            }

            @Override
            public Optional<GainMap> gainMap(MediaSource source, ImageDecoderOptions options) throws IOException,
                    MediaException, InterruptedException {
                return HeicDecoder.decodeGainMap(source, options);
            }

            @Override
            public List<AuxiliaryImage> auxiliaryImages(MediaSource source, MediaLimits limits) throws IOException,
                    MediaException, InterruptedException {
                return HeicDecoder.auxiliaryImages(source, limits);
            }

            @Override
            public DecodedImage auxiliaryImage(MediaSource source, int index, ImageDecoderOptions options)
                    throws IOException, MediaException, InterruptedException {
                return HeicDecoder.decodeAuxiliaryImage(source, index, options);
            }
        });
    }

    /**
     * Restores H.264 first pass statistics, checks that they serialize back to the input, and for statistics of
     * pictures of at most 64x64 pixels codes the second pass of a few more frames than they measured with them.
     */
    @FuzzTest
    void h264FirstPassStats(byte[] data) throws Exception {
        var run = Fuzz.start("h264FirstPassStats");
        var parsed = run.value("parse", () -> H264FirstPassStats.fromByteArray(data));
        if (parsed.isEmpty()) {
            return;
        }
        var stats = parsed.get();
        if (!Arrays.equals(stats.toByteArray(), data)) {
            throw new AssertionError("first pass statistics do not serialize back to their input");
        }
        run.output();
        if (stats.width() > 64 || stats.height() > 64) {
            run.skip("statistics of pictures larger than 64x64");
            return;
        }
        run.step("second pass", () -> {
            var options = H264EncoderOptions.builder().bitrate(100_000).lookahead(4).bFrames(2).limits(Fuzz.LIMITS)
                    .firstPassStats(stats).build();
            var picture = YuvPicture.allocate(stats.width(), stats.height(), ChromaFormat.YUV420, false,
                    ColorInfo.BT709_LIMITED);
            Arrays.fill(picture.y(), (byte) 100);
            Arrays.fill(picture.u(), (byte) 128);
            Arrays.fill(picture.v(), (byte) 128);
            try (var encoder = new H264Encoder(stats.width(), stats.height(), options)) {
                var frames = Math.min(DECODED_PACKETS, stats.frameCount() + 2);
                for (var i = 0; i < frames; i++) {
                    picture.y()[i % picture.y().length] = (byte) (40 * i);
                    Codecs.encode(encoder, new VideoFrame(picture, i, 0, false), packet -> run.output());
                }
                Codecs.finish(encoder, packet -> run.output());
            }
        });
    }

    /**
     * Returns the object type of an {@code AudioSpecificConfig}, the way the CELP and TwinVQ core targets read it.
     *
     * @param config the configuration
     * @return its five-bit object type, or 0 when it is empty
     */
    private static int objectType(byte[] config) {
        return config.length == 0 ? 0 : (config[0] & 0xFF) >>> 3;
    }

    /**
     * Returns whether a value is one of a set.
     *
     * @param value the value
     * @param set the set
     * @return {@code true} when {@code set} holds {@code value}
     */
    private static boolean isOneOf(int value, int... set) {
        for (var candidate : set) {
            if (candidate == value) {
                return true;
            }
        }
        return false;
    }
}
