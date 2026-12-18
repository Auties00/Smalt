/* Ports libaom 3.12.1 (av1/encoder: the one-pass real-time path, the good-quality frame structure and the
   all-intra mode). Copyright (c) 2016, Alliance for Open Media; BSD 2-Clause License. Modified for Smalt. */
package com.github.auties00.smalt.video.av1;

import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.MediaRuntime;
import com.github.auties00.smalt.image.ChromaFormat;
import com.github.auties00.smalt.image.ColorInfo;
import com.github.auties00.smalt.image.Picture;
import com.github.auties00.smalt.image.Yuv16Picture;
import com.github.auties00.smalt.image.YuvPicture;
import com.github.auties00.smalt.internal.codec.EncoderCheckpoints;
import com.github.auties00.smalt.internal.codec.EncoderInput;
import com.github.auties00.smalt.internal.heif.EncodeImage;
import com.github.auties00.smalt.image.ops.ImageOps;
import com.github.auties00.smalt.image.ops.YuvConverter;
import com.github.auties00.smalt.internal.codec.FrameClock;
import com.github.auties00.smalt.internal.codec.RealtimeEncoderClock;
import com.github.auties00.smalt.internal.limits.LimitChecks;
import com.github.auties00.smalt.internal.task.ParallelBands;
import com.github.auties00.smalt.track.Codec;
import com.github.auties00.smalt.track.Packet;
import com.github.auties00.smalt.track.Rational;
import com.github.auties00.smalt.video.VideoEncoder;
import com.github.auties00.smalt.video.VideoFrame;
import com.github.auties00.smalt.video.av1.internal.DequantTables;
import com.github.auties00.smalt.video.av1.internal.Obu;
import com.github.auties00.smalt.video.av1.internal.SequenceHeader;
import com.github.auties00.smalt.video.av1.internal.encoder.AnnexB;
import com.github.auties00.smalt.video.av1.internal.encoder.Av1Engine;
import com.github.auties00.smalt.video.av1.internal.encoder.Av1GoodEncoder;
import com.github.auties00.smalt.video.av1.internal.encoder.Av1RtEncoder;
import com.github.auties00.smalt.video.av1.internal.encoder.Av1SvcEncoder;
import com.github.auties00.smalt.video.av1.internal.encoder.FilmGrainEstimator;
import com.github.auties00.smalt.video.av1.internal.encoder.FilmGrains;
import com.github.auties00.smalt.video.av1.internal.encoder.MetadataObus;
import com.github.auties00.smalt.video.av1.internal.encoder.StreamFormat;
import com.github.auties00.smalt.video.av1.internal.encoder.StreamTiming;
import com.github.auties00.smalt.video.av1.internal.encoder.StillFrameEncoder;
import com.github.auties00.smalt.video.av1.internal.encoder.StillSettings;

import java.io.ByteArrayOutputStream;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Objects;
import java.util.Optional;

/**
 * Encodes pictures to an AV1 stream: low-delay at a constant bitrate for real-time
 * communication and live streaming, with a lookahead at a constant quality or variable bitrate for
 * files and on-demand video, or intra-only at a constant quality, as
 * {@link Av1EncoderOptions#usage()} selects.
 *
 * <p><b>Real time</b> ({@link Av1EncoderUsage#REALTIME}, {@link Av1EncoderOptions#forRealtime()}).
 * The encoder codes frames without reordering: every picture yields at most one packet, immediately,
 * holding one temporal unit (a temporal delimiter, the sequence header on key frames, and one frame)
 * in the low-overhead bitstream format that MP4, Matroska, IVF and the AV1 RTP payload format
 * carry. The first frame is a key frame, as are frames following a call to
 * {@link #requestKeyframe()}, periodic ones when {@link Av1EncoderOptions#keyframeInterval()} is
 * set, and the first frame after a size change through {@link #reconfigure(int, int)} that the
 * references cannot predict. When frame dropping is enabled the rate control may
 * drop a frame whose buffer is empty, or a coded frame so large that it would empty the buffer;
 * {@link #encodeFrame} then returns an empty result and {@link #encode} completes no packet. With
 * {@link Av1EncoderOptions#maxKeyframeBitratePercent()} set, a key frame's size target is capped
 * and a key frame that overshoots it by more than half is coded again at a coarser quantizer.
 * With {@link Av1EncoderOptions#temporalLayers()} above one, each frame belongs to a temporal layer
 * that its OBU extension headers and {@link Av1EncoderStats#lastTemporalLayer()} report, and the
 * sequence header lists one operating point per layer subset. With
 * {@link Av1EncoderOptions#spatialLayers()} above one, each packet holds one frame per spatial layer,
 * from the lowest resolution up, and with {@link Av1EncoderOptions#switchFrameInterval()} set,
 * frames at that interval are switch frames, where a decoder of another stream with the same
 * sequence header can join.
 *
 * <p><b>Good quality</b> ({@link Av1EncoderUsage#GOOD_QUALITY}, {@link Av1EncoderOptions#ofQuality(int)},
 * {@link Av1EncoderOptions#ofBitrate(long)}, {@link Av1EncoderOptions#forArchive()}). Pictures
 * are copied into a lookahead of {@link Av1EncoderOptions#lookahead()} frames and coded a frame
 * group at a time, once the lookahead is full: every {@link #encode} then codes about one picture while it
 * takes the next frame, so that the encoder holds at most a group of frames more than the lookahead, and
 * {@link #finish()} and the polls after it code the rest. Each group of up to 16 frames is coded as a
 * pyramid: its last frame first, temporally filtered and hidden, then the frames before it,
 * predicting from up to seven earlier and later frames and from averages of a past and a future
 * one; every packet still holds exactly one shown frame, in display order, with the hidden frames
 * it depends on, so packets need no reordering. Key frames are coded with the still image search,
 * at the first picture, on request, at the key frame interval, at detected scene cuts and at a
 * size change through {@link #reconfigure(int, int)} that the references cannot predict; a frame
 * group never spans a size change. With a {@link Av1EncoderOptions#quality()} the quantizers
 * follow a constant quality, finer for the frames the group predicts from most; without one, each
 * group's quantizers are scaled to spend {@link Av1EncoderOptions#bitrate()}. Frames are never
 * dropped, and {@link #encodeFrame} is not available in this usage.
 *
 * <p><b>Intra only</b> ({@link Av1EncoderUsage#ALL_INTRA}, {@link Av1EncoderOptions#forIntraOnly(int)}).
 * Every frame is a key frame coded at the constant quality with the still image search the AVIF
 * encoder uses, and frames are never dropped.
 *
 * <p>Every usage codes the options' picture format: 4:2:0, 4:2:2, 4:4:4 or monochrome
 * ({@link Av1EncoderOptions#chromaFormat()}), at 8, 10 or 12 bits ({@link Av1EncoderOptions#bitDepth()}),
 * in the main, high or professional profile. In the real-time and good-quality usages, a picture is
 * coded as it is when it is a {@link YuvPicture} (at 8 bits) or a {@link Yuv16Picture} of the
 * options' depth (above), in the options' chroma format and with the matrix and range of
 * {@link Av1EncoderOptions#color()}, and is converted to that format, depth and color first
 * otherwise; the intra-only usage converts pictures the same way. The stream signals the options'
 * color.
 *
 * <p>Every usage writes metadata OBUs after the temporal delimiter and sequence header of a packet:
 * the {@linkplain ColorInfo#contentLightLevel() content light level} and
 * {@linkplain ColorInfo#masteringDisplay() mastering display} of {@link Av1EncoderOptions#color()}
 * ({@code METADATA_TYPE_HDR_CLL} and {@code METADATA_TYPE_HDR_MDCV}) in every packet holding a key
 * frame, and the {@linkplain com.github.auties00.smalt.video.FrameSideData#closedCaptions() closed
 * captions} of a frame's side data as ITU-T T.35 metadata ({@code METADATA_TYPE_ITUT_T35}) holding
 * ATSC A/53 caption data, in the packet that shows the frame; the captions of a frame the rate
 * control drops go with the next packet.
 *
 * <p>Packets hold the low-overhead OBUs of their temporal unit; with
 * {@link Av1EncoderOptions#annexB()} every usage writes them in the length-delimited format of the
 * specification's Annex B instead, for raw {@code .obu} streams.
 *
 * <p>An encoder is used by one thread at a time, except {@link #requestKeyframe()}, which any
 * thread may call at any time; a request is never lost. Packet timestamps are the frames'
 * timestamps; frames without a timestamp are numbered at the nominal frame rate in the configured
 * time base.
 *
 * @implNote This implementation reconstructs every frame with the module's AV1 decoder kernels,
 * so its references are exactly what any decoder reconstructs. With several threads, the
 * superblock rows of inter frames run in a wavefront, tile columns run in parallel and CDEF
 * filters rows in parallel; the stream does not depend on the thread count.
 */
public final class Av1Encoder implements VideoEncoder {
    /**
     * The most threads an automatic thread count ({@link Av1EncoderOptions#threads()} 0) takes.
     */
    private static final int MAX_AUTOMATIC_THREADS = 64;

    /**
     * The current options.
     */
    private Av1EncoderOptions options;

    /**
     * The picture width.
     */
    private int width;

    /**
     * The picture height.
     */
    private int height;

    /**
     * The complete packets not polled yet.
     */
    private final ArrayDeque<Packet> packets = new ArrayDeque<>();

    /**
     * Whether {@link #finish()} ran and the pictures a good-quality encoder still holds are coded as the packets are
     * polled.
     */
    private boolean finishing;

    private int savedGrainSeed;

    private boolean savedEstimator;

    private byte[] savedCaptions;

    /**
     * The coding engine of the usage: the real-time loop, the good-quality loop or the intra-only
     * frame encoder.
     */
    private Av1Engine engine;

    /**
     * The pool scope of the encoder's work.
     */
    private final ParallelBands.Operation operation = new ParallelBands.Operation();

    /**
     * The timestamps, the key frame request and the counters of the coded frames.
     */
    private final RealtimeEncoderClock clock;

    /**
     * The converter of the real-time usage's pictures, owning their converted copies; the
     * good-quality lookahead keeps its pictures, so its conversions are new pictures.
     */
    private final YuvConverter converter;

    /**
     * Whether {@link #close()} was called.
     */
    private boolean closed;

    /**
     * The film grain seed of the next intra-only frame, or -1 before the first.
     */
    private int intraGrainSeed = -1;

    /**
     * The denoiser and grain estimator of {@link Av1EncoderOptions#denoiseLevel()}, or {@code null}.
     */
    private FilmGrainEstimator estimator;

    /**
     * The film grain the last {@link #prepare} estimated or looked up, or {@code null}.
     */
    private Av1FilmGrain preparedGrain;

    /**
     * The closed captions of the frames passed but not yet in a packet, as {@code cc_data}
     * constructs, in the real-time and intra-only usages.
     */
    private final ByteArrayOutputStream pendingCaptions = new ByteArrayOutputStream();

    /**
     * The closed captions of the pictures in the good-quality lookahead, with their timestamps, in
     * display order.
     */
    private final ArrayDeque<Captions> lookaheadCaptions = new ArrayDeque<>();

    /**
     * The closed captions of a picture in the good-quality lookahead.
     *
     * @param pts the picture's timestamp
     * @param ccData the {@code cc_data} constructs
     */
    static {
        EncoderCheckpoints.register(Av1Encoder.class, encoder -> ((Av1Encoder) encoder).checkpoint());
    }

    private record Captions(long pts, byte[] ccData) {
    }

    /**
     * Converts a picture to the coded format and, with denoising, denoises it, leaving its film
     * grain in {@link #preparedGrain}.
     *
     * @param picture the source picture, in any format the encoder accepts
     * @param converter the converter of an 8-bit conversion, or {@code null} to allocate
     * @param pts the frame's timestamp, for the film grain table
     * @return the picture to code
     * @throws MediaException.Unsupported if the picture has no form the encoder codes
     * @throws InterruptedException if the thread is interrupted
     */
    private Picture prepare(Picture picture, YuvConverter converter, long pts)
            throws MediaException.Unsupported, InterruptedException {
        var coded = toCoded(picture, converter);
        if (options.denoiseLevel().isEmpty()) {
            preparedGrain = tableGrain(pts);
            return coded;
        }
        if (estimator == null) {
            estimator = new FilmGrainEstimator(options.chromaFormat(), options.bitDepth(),
                    options.denoiseLevel().getAsInt());
        }
        var result = estimator.run(coded, threads(options));
        preparedGrain = result.grain();
        return result.picture();
    }

    /**
     * Constructs an encoder for a picture size.
     *
     * @param width the picture width in pixels, positive
     * @param height the picture height in pixels, positive
     * @param options the encoder settings
     * @throws IllegalArgumentException if a dimension is not positive, the grain of an entry of the
     * {@linkplain Av1EncoderOptions#filmGrain() film grain table} cannot be coded in the picture
     * format (in 4:2:0, one chroma plane has scaling points and the other none, or there are chroma
     * points but no luma points), or the {@linkplain Av1EncoderOptions#firstPassStatistics() first
     * pass statistics} measured pictures of another size
     * @throws MediaException.LimitExceeded if the picture exceeds the options' limits
     */
    public Av1Encoder(int width, int height, Av1EncoderOptions options) throws MediaException.LimitExceeded {
        this.options = Objects.requireNonNull(options, "options");
        options.filmGrain().ifPresent(table -> table.entries().forEach(entry -> entry.grain()
                .ifPresent(grain -> StreamFormat.checkFilmGrain(grain, options.chromaFormat()))));
        this.engine = switch (options.usage()) {
            case ALL_INTRA -> newStill(width, height, options);
            case GOOD_QUALITY -> newGood(width, height, options);
            case REALTIME -> newRealtime(width, height, options);
        };
        this.width = width;
        this.height = height;
        this.clock = new RealtimeEncoderClock(options.frameRate(), options.timeBase());
        this.converter = YuvConverter.create(options.chromaFormat(), options.color());
        apply(options);
    }

    /**
     * Constructs an encoder for a picture size with the {@link Av1EncoderOptions#defaults()}.
     *
     * @param width the picture width in pixels, positive
     * @param height the picture height in pixels, positive
     * @throws IllegalArgumentException if a dimension is not positive
     * @throws MediaException.LimitExceeded if the picture exceeds the default limits
     */
    public Av1Encoder(int width, int height) throws MediaException.LimitExceeded {
        this(width, height, Av1EncoderOptions.defaults());
    }

    /**
     * Creates the intra-only frame encoder of a picture size.
     *
     * @param width the picture width
     * @param height the picture height
     * @param options the options, with a quality
     * @return the encoder
     */
    private static StillFrameEncoder newStill(int width, int height, Av1EncoderOptions options)
            throws MediaException.LimitExceeded {
        checkSize(width, height, options);
        var settings = StillSettings.of(DequantTables.qualityToQindex(options.quality().orElseThrow()),
                options.speed().level(Av1EncoderUsage.ALL_INTRA)).tiles(options.tileColumnsLog2(),
                        options.tileRowsLog2())
                .threads(threads(options)).filmGrain(signalsGrain(options))
                .screenContent(options.screenContent() == Av1ScreenContent.ALWAYS)
                .detectScreenContent(options.screenContent() == Av1ScreenContent.DETECT);
        return new StillFrameEncoder(width, height, SequenceHeader.layoutOf(options.chromaFormat()),
                options.bitDepth(), options.color(), settings, options.limits());
    }

    /**
     * Creates the good-quality encoding loop of a picture size.
     *
     * @param width the picture width
     * @param height the picture height
     * @param options the encoder settings
     * @return the loop
     */
    private static Av1GoodEncoder newGood(int width, int height, Av1EncoderOptions options)
            throws MediaException.LimitExceeded {
        checkSize(width, height, options);
        var good = new Av1GoodEncoder(width, height, streamFormat(options), options.limits());
        var statistics = options.firstPassStatistics().orElse(null);
        if (statistics != null) {
            if (statistics.width() != width || statistics.height() != height) {
                throw new IllegalArgumentException("first pass statistics of " + statistics.width() + "x"
                        + statistics.height() + " pictures for an encoder of " + width + "x" + height);
            }
            var frames = statistics.frameCount();
            var totalBits = (long) (options.bitrate() * (frames / options.frameRate().toDouble()));
            good.twoPass(statistics.values(), frames, totalBits);
        }
        return good;
    }

    /**
     * Creates the real-time encoding loop of a picture size: the loop of a single spatial layer,
     * or of {@link Av1EncoderOptions#spatialLayers()} layers.
     *
     * @param width the picture width
     * @param height the picture height
     * @param options the encoder settings
     * @return the loop
     */
    private static Av1Engine newRealtime(int width, int height, Av1EncoderOptions options)
            throws MediaException.LimitExceeded {
        checkSize(width, height, options);
        if (options.spatialLayers() > 1) {
            return new Av1SvcEncoder(width, height, streamFormat(options), options.spatialLayers(),
                    options.temporalLayers(), options.limits());
        }
        return new Av1RtEncoder(width, height, streamFormat(options), options.temporalLayers(), options.limits());
    }

    /**
     * Returns the stream format of the options' predicted usages.
     *
     * @param options the encoder settings
     * @return the format
     */
    private static StreamFormat streamFormat(Av1EncoderOptions options) {
        return new StreamFormat(options.chromaFormat(), options.bitDepth(), options.color(), signalsGrain(options),
                options.screenContent(), new StreamTiming(options.timingInfo(), options.timeBase(), options.frameRate(),
                        options.quality().isPresent() ? 0 : options.bitrate(),
                        options.usage() == Av1EncoderUsage.GOOD_QUALITY ? Av1GoodEncoder.DECODES_PER_SHOWN_FRAME : 1,
                        options.usage() == Av1EncoderUsage.REALTIME ? Av1RtEncoder.displayDelay(options.temporalLayers())
                                : StreamTiming.DISPLAY_DELAY_FRAMES),
                options.superResolution().orElse(8));
    }

    /**
     * Returns whether the options' stream signals film grain.
     *
     * @param options the encoder settings
     * @return {@code true} with a film grain table or denoising
     */
    private static boolean signalsGrain(Av1EncoderOptions options) {
        return options.filmGrain().isPresent() || options.denoiseLevel().isPresent();
    }

    /**
     * Returns the film grain of a frame from the options' table.
     *
     * @param pts the frame's timestamp in the time base
     * @return the grain, or {@code null} for none
     */
    private Av1FilmGrain tableGrain(long pts) {
        var table = options.filmGrain().orElse(null);
        if (table == null) {
            return null;
        }
        var base = options.timeBase();
        var units = Math.multiplyExact(pts, (long) base.numerator());
        var seconds = Math.floorDiv(units, base.denominator());
        var nanos = Math.floorMod(units, (long) base.denominator()) * 1_000_000_000L / base.denominator();
        return seconds < 0 ? null : table.lookup(Duration.ofSeconds(seconds, nanos)).orElse(null);
    }

    /**
     * Checks a picture size against the options' limits.
     *
     * @param width the picture width
     * @param height the picture height
     * @param options the encoder settings
     * @throws IllegalArgumentException if a dimension is not positive
     * @throws MediaException.LimitExceeded if the picture exceeds the limits
     */
    private static void checkSize(int width, int height, Av1EncoderOptions options)
            throws MediaException.LimitExceeded {
        if (width < 1 || height < 1) {
            throw new IllegalArgumentException("invalid picture size " + width + "x" + height);
        }
        LimitChecks.checkEncoderSize(width, height);
        LimitChecks.checkPictureLimits(options.limits(), width, height);
    }

    /**
     * Passes the options' rate control and coding settings to the encoding loop.
     *
     * @param options the settings to apply
     */
    private void apply(Av1EncoderOptions options) {
        clock.clock().setFrameRate(options.frameRate());
        var minQindex = DequantTables.quantizerToQindex(options.minQuantizer());
        var maxQindex = DequantTables.quantizerToQindex(options.maxQuantizer());
        switch (engine) {
            case Av1GoodEncoder good -> good.configure(new Av1GoodEncoder.Settings(
                    options.speed().level(Av1EncoderUsage.GOOD_QUALITY),
                    options.quality().isPresent() ? DequantTables.qualityToQindex(options.quality().getAsInt()) : -1,
                    options.bitrate(), options.frameRate().toDouble(), minQindex, maxQindex,
                    options.keyframeInterval().orElse(0), options.lookahead(), options.tileColumnsLog2(),
                    threads(options), options.tileRowsLog2()));
            case Av1RtEncoder realtime -> realtime.configure(realtimeSettings(options, minQindex, maxQindex));
            case Av1SvcEncoder svc -> svc.configure(realtimeSettings(options, minQindex, maxQindex));
            case StillFrameEncoder _ -> {
            }
        }
    }

    /**
     * Returns the real-time loop settings of the options.
     *
     * @param options the encoder settings
     * @param minQindex the smallest quantizer index
     * @param maxQindex the largest quantizer index
     * @return the settings
     */
    private static Av1RtEncoder.Settings realtimeSettings(Av1EncoderOptions options, int minQindex, int maxQindex) {
        return new Av1RtEncoder.Settings(options.bitrate(), options.frameRate().toDouble(), minQindex, maxQindex,
                options.keyframeInterval().orElse(0), options.speed().level(), options.errorResilient(),
                options.dropFrames() ? 30 : 0, (int) options.bufferSize().toMillis(),
                (int) options.initialBufferLevel().toMillis(), (int) options.optimalBufferLevel().toMillis(),
                options.tileColumnsLog2(), threads(options), options.adaptiveQuantization(),
                options.maxKeyframeBitratePercent().orElse(0), options.tileRowsLog2(),
                options.switchFrameInterval().orElse(0));
    }

    /**
     * Returns the number of threads the options ask for, with the automatic count resolved.
     *
     * @param options the encoder settings
     * @return the thread count, at least 1
     */
    private static int threads(Av1EncoderOptions options) {
        return options.threads() == 0 ? Math.min(MAX_AUTOMATIC_THREADS, MediaRuntime.parallelism()) : options.threads();
    }

    /**
     * {@return the current options, as last set by the constructor or {@link #reconfigure(Av1EncoderOptions)}}
     */
    public Av1EncoderOptions options() {
        return options;
    }

    @Override
    public Codec codec() {
        return Codec.AV1;
    }

    @Override
    public int width() {
        return width;
    }

    @Override
    public int height() {
        return height;
    }

    @Override
    public Rational timeBase() {
        return options.timeBase();
    }

    /**
     * {@inheritDoc}
     * <p>The record is an {@code av1C} codec configuration record holding the sequence header OBU;
     * it changes after a {@link #reconfigure(int, int)} that needs a new sequence header. In the
     * good-quality usage it then describes the pictures passed since, while the packets of the
     * pictures still in the lookahead carry the previous sequence header in band.
     */
    @Override
    public Optional<byte[]> codecConfig() {
        return Optional.of(engine.codecConfigurationRecord());
    }

    /**
     * {@inheritDoc}
     *
     * <p>A good-quality encoder codes one picture per call once its lookahead is full, two when it would otherwise fall
     * behind its input. The packets do not depend on which call codes a picture.
     *
     * @throws IllegalArgumentException if the picture size differs from the encoder's or the
     * timestamp does not follow the previous one
     * @throws IllegalStateException if the encoder is closed
     * @throws MediaException.Unsupported if the picture has no form the encoder codes, such as ink separations or
     * Y'CbCr samples whose matrix has no fixed-point coefficients
     * @throws MediaException.CapacityExceeded if a frame the call codes exceeds 2 GiB, which ends a
     * good-quality stream: the encoder cannot drop a picture others are predicted from
     * @throws InterruptedException if the thread is interrupted
     */
    @Override
    public void encode(VideoFrame frame)
            throws MediaException.Unsupported, MediaException.CapacityExceeded, InterruptedException {
        if (engine instanceof Av1GoodEncoder good) {
            encodeGood(good, frame);
            return;
        }
        encodeFrame(frame).ifPresent(packets::add);
    }

    @Override
    public Packet poll() throws MediaException.CapacityExceeded, InterruptedException {
        ParallelBands.checkStop();
        var packet = packets.poll();
        while (packet == null && finishing && !closed) {
            // a hidden picture completes no packet
            finishNext();
            packet = packets.poll();
        }
        return packet;
    }

    private void finishNext() throws MediaException.CapacityExceeded, InterruptedException {
        try (var _ = ParallelBands.operation(operation)) {
            finishing = ((Av1GoodEncoder) engine).finishNext(this::complete);
        }
    }

    /**
     * Records the whole state for a writer that takes a finish back: the clock, the good-quality loop with its
     * references and lookahead, the captions waiting for their packet and the packets not polled. The other usages
     * need no record of their engine: their finish codes nothing, and neither do the polls after it.
     *
     * @return the checkpoint, whose restore may run more than once
     */
    private EncoderCheckpoints.Checkpoint checkpoint() {
        var timing = clock.checkpoint();
        var coder = engine instanceof Av1GoodEncoder good ? good.checkpoint() : null;
        var queued = new ArrayList<>(packets);
        var captions = new ArrayList<>(lookaheadCaptions);
        var ending = finishing;
        return new EncoderCheckpoints.Checkpoint() {
            @Override
            public void restore() {
                timing.run();
                if (coder != null) {
                    coder.restore();
                }
                packets.clear();
                packets.addAll(queued);
                lookaheadCaptions.clear();
                lookaheadCaptions.addAll(captions);
                finishing = ending;
            }

            @Override
            public void release() {
                if (coder != null) {
                    coder.release();
                }
            }
        };
    }

    /**
     * Keeps the state before a call takes a frame, for {@link #restore()}.
     */
    private void save() {
        clock.save();
        savedGrainSeed = intraGrainSeed;
        savedEstimator = estimator != null;
        if (savedEstimator) {
            estimator.save();
        }
        savedCaptions = pendingCaptions.size() > 0 ? pendingCaptions.toByteArray() : null;
        switch (engine) {
            case Av1RtEncoder realtime -> realtime.save();
            case Av1SvcEncoder svc -> svc.save();
            default -> {
                // a good-quality encoder goes back by itself, and an intra one keeps nothing between frames
            }
        }
    }

    /**
     * Goes back to the state {@link #save()} kept, when the call fails or is interrupted, so that it had no effect.
     */
    private void restore() {
        clock.restore();
        intraGrainSeed = savedGrainSeed;
        if (savedEstimator) {
            estimator.restore();
        } else {
            estimator = null;
        }
        pendingCaptions.reset();
        if (savedCaptions != null) {
            pendingCaptions.writeBytes(savedCaptions);
        }
        switch (engine) {
            case Av1RtEncoder realtime -> realtime.restore();
            case Av1SvcEncoder svc -> svc.restore();
            default -> {
            }
        }
    }

    /**
     * Adds a picture to the good-quality lookahead and codes the next one due, queuing the packets it completes.
     *
     * @param good the good-quality loop
     * @param frame the picture and its timestamp
     * @throws MediaException.Unsupported if the picture has no form the encoder codes
     * @throws MediaException.CapacityExceeded if the coded frame exceeds a size the format can hold
     * @throws InterruptedException if the thread is interrupted
     */
    private void encodeGood(Av1GoodEncoder good, VideoFrame frame)
            throws MediaException.Unsupported, MediaException.CapacityExceeded, InterruptedException {
        Objects.requireNonNull(frame, "frame");
        ParallelBands.checkStop();
        try (var _ = ParallelBands.operation(operation)) {
            checkOpen();
            checkSize(frame);
            while (finishing) {
                // a frame after finish() continues the stream once the pictures held are coded
                finishing = good.finishNext(this::complete);
            }
            var timing = clock.clock().resolve(frame);
            save();
            var captions = frame.sideData().closedCaptions();
            var completed = false;
            try {
                var forced = clock.takeKeyframe(false);
                clock.clock().commit(timing.pts());
                var coded = prepare(frame.picture(), null, timing.pts());
                captions.ifPresent(cc -> lookaheadCaptions.add(new Captions(timing.pts(), cc)));
                good.encode(coded, timing.pts(), timing.duration(), forced, preparedGrain, this::complete);
                completed = true;
            } finally {
                if (!completed) {
                    restore();
                    if (!lookaheadCaptions.isEmpty() && lookaheadCaptions.peekLast().pts() == timing.pts()) {
                        lookaheadCaptions.removeLast();
                    }
                }
            }
        }
    }

    /**
     * Counts a good-quality temporal unit and queues it as a packet for {@link #poll()}.
     *
     * @param unit the temporal unit
     */
    private void complete(Av1GoodEncoder.Unit unit) {
        var captions = new ByteArrayOutputStream();
        while (!lookaheadCaptions.isEmpty() && lookaheadCaptions.peekFirst().pts() <= unit.pts()) {
            captions.writeBytes(lookaheadCaptions.pollFirst().ccData());
        }
        var data = packetData(withMetadata(unit.data(), unit.key(), captions.toByteArray()));
        packets.add(clock.delivered(data, new FrameClock.Timing(unit.pts(), unit.duration()), unit.key()));
    }

    /**
     * Returns a temporal unit with its metadata OBUs: the high-dynamic-range metadata of the
     * options' color on key frames and the closed captions.
     *
     * @param unit the temporal unit
     * @param key whether the unit holds a key frame
     * @param ccData the {@code cc_data} constructs of the closed captions, or an empty array
     * @return the unit, with the metadata OBUs after its temporal delimiter and sequence header
     */
    private byte[] withMetadata(byte[] unit, boolean key, byte[] ccData) {
        var metadata = new ByteArrayOutputStream();
        if (key) {
            MetadataObus.writeHdr(metadata, options.color());
        }
        MetadataObus.writeCaptions(metadata, ccData);
        return MetadataObus.insert(unit, metadata.toByteArray());
    }

    /**
     * Returns the bytes of a packet holding a temporal unit in the options' packet format.
     *
     * @param unit the temporal unit, low-overhead OBUs
     * @return the unit itself, or its Annex B form when {@link Av1EncoderOptions#annexB()} is set
     */
    private byte[] packetData(byte[] unit) {
        return options.annexB() ? AnnexB.temporalUnit(unit) : unit;
    }

    /**
     * Checks that the encoder is open.
     *
     * @throws IllegalStateException if the encoder is closed
     */
    private void checkOpen() {
        if (closed) {
            throw new IllegalStateException("encoder is closed");
        }
    }

    /**
     * Checks that a picture has the encoder's size.
     *
     * @param frame the frame about to be coded
     * @throws IllegalArgumentException if the picture size differs from the encoder's
     */
    private void checkSize(VideoFrame frame) {
        var picture = frame.picture();
        if (picture.width() != width || picture.height() != height) {
            throw new IllegalArgumentException("picture is " + picture.width() + "x" + picture.height()
                    + ", encoder expects " + width + "x" + height);
        }
    }

    /**
     * Encodes one picture and returns its packet, which {@link #poll()} then does not return, in the real-time and
     * intra-only usages.
     *
     * <p>The frame is a key frame when it is the first, {@link #requestKeyframe()} was called since
     * the last frame, the interval of {@link Av1EncoderOptions#keyframeInterval()} is due, or it is
     * the first after a {@link #reconfigure(int, int)} that the references cannot predict.
     *
     * @param frame the picture and its timestamp
     * @return the packet, or empty when the rate control dropped the frame
     * @throws IllegalArgumentException if the picture size differs from the encoder's or the
     * timestamp does not follow the previous one
     * @throws IllegalStateException if the encoder is closed or codes in the good-quality usage,
     * whose packets {@link #poll()} returns after {@link #encode}
     * @throws MediaException.Unsupported if the picture has no form the encoder codes, such as ink
     * separations or Y'CbCr samples whose matrix has no fixed-point coefficients
     * @throws MediaException.CapacityExceeded if the coded frame exceeds 2 GiB
     * @throws InterruptedException if the thread is interrupted
     */
    public Optional<Packet> encodeFrame(VideoFrame frame)
            throws MediaException.Unsupported, MediaException.CapacityExceeded, InterruptedException {
        Objects.requireNonNull(frame, "frame");
        ParallelBands.checkStop();
        try (var _ = ParallelBands.operation(operation)) {
            checkOpen();
            if (engine instanceof Av1GoodEncoder) {
                throw new IllegalStateException("a good-quality encoder holds frames back; use encode(frame), "
                        + "poll() and requestKeyframe()");
            }
            checkSize(frame);
            var timing = clock.clock().resolve(frame);
            save();
            var completed = false;
            try {
                var packet = encodeFrame(frame, timing);
                completed = true;
                return packet;
            } finally {
                if (!completed) {
                    restore();
                } else if (engine instanceof Av1SvcEncoder svc) {
                    svc.release();
                }
            }
        }
    }

    private Optional<Packet> encodeFrame(VideoFrame frame, FrameClock.Timing timing)
            throws MediaException.Unsupported, MediaException.CapacityExceeded, InterruptedException {
        var forced = clock.takeKeyframe(false);
        var picture = frame.picture();
        frame.sideData().closedCaptions().ifPresent(pendingCaptions::writeBytes);
        var predicted = !(engine instanceof StillFrameEncoder);
        var coded = prepare(picture, predicted ? converter : null, timing.pts());
        var data = switch (engine) {
            case Av1RtEncoder realtime -> realtime.encode(coded, forced, preparedGrain, timing.pts());
            case Av1SvcEncoder svc -> svc.encode(coded, forced, preparedGrain, timing.pts());
            default -> encodeIntra((StillFrameEncoder) engine, coded, preparedGrain);
        };
        if (data == null) {
            clock.dropped(timing);
            return Optional.empty();
        }
        var key = switch (engine) {
            case Av1RtEncoder realtime -> realtime.lastKeyFrame();
            case Av1SvcEncoder svc -> svc.lastKeyFrame();
            default -> true;
        };
        data = packetData(withMetadata(data, key, pendingCaptions.toByteArray()));
        pendingCaptions.reset();
        return Optional.of(clock.coded(data, timing, key));
    }

    /**
     * Codes a picture as an intra-only key frame.
     *
     * @param still the intra-only frame encoder
     * @param picture the picture to code
     * @param grain the frame's film grain, or {@code null} for none
     * @return the temporal unit: a temporal delimiter, the sequence header and the frame
     * @throws MediaException.Unsupported if the picture has no form the encoder codes
     * @throws MediaException.CapacityExceeded if the coded frame exceeds a size the format can hold
     * @throws InterruptedException if the thread is interrupted
     */
    private byte[] encodeIntra(StillFrameEncoder still, Picture picture, Av1FilmGrain grain)
            throws MediaException.Unsupported, MediaException.CapacityExceeded, InterruptedException {
        var seq = still.sequenceHeader();
        if (seq.filmGrainPresent) {
            var seed = intraGrainSeed >= 0 ? intraGrainSeed : grain != null ? grain.randomSeed() : 0;
            var data = grain == null ? null : FilmGrains.toData(grain, seq);
            if (data != null) {
                data.seed = seed;
            }
            still.filmGrain(data);
            intraGrainSeed = FilmGrains.nextSeed(seed);
        }
        EncodeImage image;
        try {
            image = EncodeImage.of("av1", picture, options.chromaFormat(), options.bitDepth(), options.color(), false,
                    false);
        } catch (MediaException.CapacityExceeded exception) {
            throw EncoderInput.oversized(exception);
        }
        var chromaWidth = image.chromaWidth();
        var obus = still.encode(image.planes(), new int[]{image.width(), chromaWidth, chromaWidth});
        var data = new byte[obus.length + 2];
        // A temporal delimiter OBU header with obu_has_size_field set, then its zero payload size.
        data[0] = (byte) (Obu.OBU_TD << 3 | 0x02);
        System.arraycopy(obus, 0, data, 2, obus.length);
        return data;
    }

    /**
     * Returns a picture as the real-time and good-quality engines code it: in the options' chroma
     * format with the matrix and range of the options' color, a {@link YuvPicture} at 8 bits and a
     * {@link Yuv16Picture} of the options' depth above.
     *
     * @param picture the picture to code
     * @param converter the converter that writes an 8-bit conversion into its own picture, or
     * {@code null} to allocate a new one
     * @return the picture itself when it already has that format, depth, matrix and range,
     * otherwise a converted copy, which {@code converter} overwrites on its next call
     * @throws MediaException.Unsupported if the picture has no form the encoder codes
     */
    private Picture toCoded(Picture picture, YuvConverter converter) throws MediaException.Unsupported {
        var color = options.color();
        var format = options.chromaFormat();
        var depth = options.bitDepth();
        try {
            if (depth == 8) {
                if (picture instanceof YuvPicture yuv && yuv.chromaFormat() == format
                        && sameSamples(yuv.color(), color)) {
                    return yuv;
                }
                return converter != null ? converter.convert(picture) : ImageOps.toYuv(picture, format, color);
            }
            if (picture instanceof Yuv16Picture yuv && yuv.chromaFormat() == format && yuv.bitDepth() == depth
                    && sameSamples(yuv.color(), color)) {
                return yuv;
            }
            return ImageOps.toYuv16(picture, format, color, depth);
        } catch (MediaException.CapacityExceeded exception) {
            throw EncoderInput.oversized(exception);
        }
    }

    /**
     * Returns whether two color descriptions give the same Y'CbCr samples for the same image.
     *
     * @param first one description
     * @param second the other description
     * @return {@code true} when the matrix and the range match
     */
    private static boolean sameSamples(ColorInfo first, ColorInfo second) {
        return first.matrix() == second.matrix() && first.range() == second.range();
    }

    /**
     * Ends the stream of a good-quality encoder, which codes the pictures it holds back one by one, the next ones
     * as their packets are polled; the other usages hold no pictures back. The encoder stays usable: later
     * pictures continue the stream in new frame groups, predicting from the frames already coded.
     *
     * @throws IllegalStateException if the encoder is closed
     * @throws MediaException.CapacityExceeded if a frame the call codes exceeds 2 GiB, which ends a
     * good-quality stream: the encoder cannot drop a picture others are predicted from
     * @throws InterruptedException if the thread is interrupted
     */
    @Override
    public void finish() throws MediaException.CapacityExceeded, InterruptedException {
        checkOpen();
        ParallelBands.checkStop();
        if (engine instanceof Av1GoodEncoder) {
            finishNext();
        }
    }

    /**
     * {@inheritDoc}
     * <p>Any thread may call this at any time. In the good-quality usage, the next picture passed
     * to {@link #encode} becomes a key frame; in the intra-only usage, every frame already is one.
     */
    @Override
    public void requestKeyframe() throws MediaException.Unsupported {
        clock.requestKeyframe();
    }

    /**
     * Changes the target bitrate; the next frame's target follows it. In the real-time usage the
     * buffer model keeps its fullness, clipped to the new buffer size.
     *
     * @param bitrate the bitrate in bits per second, positive
     * @throws IllegalArgumentException if {@code bitrate} is not positive
     * @throws IllegalStateException if the encoder is closed or codes at a constant
     * {@link Av1EncoderOptions#quality()}
     */
    @Override
    public void setTargetBitrate(long bitrate) throws MediaException.Unsupported {
        checkOpen();
        if (options.quality().isPresent()) {
            throw new IllegalStateException("an av1 encoder coding at a constant quality has no target bitrate");
        }
        try {
            reconfigure(options.toBuilder().bitrate(bitrate).build());
        } catch (MediaException.LimitExceeded exception) {
            throw new AssertionError("a new bitrate keeps the picture size, the limits and the tools the encoder was"
                    + " built with", exception);
        }
    }

    /**
     * Changes the settings of a running encoder; the next frame uses them.
     *
     * @param options the new options
     * @throws IllegalArgumentException if the time base, color description, temporal or spatial
     * layers, limits, usage, picture format, film grain table, denoising level, first pass statistics,
     * timing information, super-resolution or packet format ({@link Av1EncoderOptions#annexB()}) differ
     * from the current options, the frame rate differs while
     * {@linkplain Av1EncoderOptions#timingInfo() timing information} is signaled, or the
     * {@linkplain Av1EncoderOptions#screenContent() screen content tools} differ outside the
     * intra-only usage
     * @throws IllegalStateException if the encoder is closed
     * @throws MediaException.LimitExceeded if the picture exceeds the new options' limits
     */
    public void reconfigure(Av1EncoderOptions options) throws MediaException.LimitExceeded {
        Objects.requireNonNull(options, "options");
        checkOpen();
        var current = this.options;
        if (!options.timeBase().equals(current.timeBase()) || !options.color().equals(current.color())
                || !options.limits().equals(current.limits()) || options.temporalLayers() != current.temporalLayers()
                || options.spatialLayers() != current.spatialLayers()
                || options.usage() != current.usage()
                || options.chromaFormat() != current.chromaFormat() || options.bitDepth() != current.bitDepth()
                || !options.filmGrain().equals(current.filmGrain())
                || !options.denoiseLevel().equals(current.denoiseLevel())
                || !options.firstPassStatistics().equals(current.firstPassStatistics())
                || options.usage() != Av1EncoderUsage.ALL_INTRA && options.screenContent() != current.screenContent()
                || options.timingInfo() != current.timingInfo()
                || !options.superResolution().equals(current.superResolution())
                || options.annexB() != current.annexB()
                || options.timingInfo() != Av1TimingInfo.NONE && !options.frameRate().equals(current.frameRate())) {
            throw new IllegalArgumentException("the time base, color description, temporal and spatial layers, "
                    + "limits, "
                    + "usage, picture format, film grain, denoising, first pass statistics, timing information "
                    + "super-resolution and packet format of a running av1 encoder, the frame rate it signals and "
                    + "the screen content tools of a predicted one cannot change");
        }
        if (engine instanceof StillFrameEncoder still && stillSettingsChange(current, options)) {
            var next = newStill(width, height, options);
            still.close();
            engine = next;
        }
        this.options = options;
        apply(options);
    }

    /**
     * Returns whether two options give the intra-only frame encoder different settings.
     *
     * @param current the options the frame encoder was built with
     * @param next the new options
     * @return {@code true} when the quality, speed, tile columns or rows, thread count or screen
     * content tools differ
     */
    private static boolean stillSettingsChange(Av1EncoderOptions current, Av1EncoderOptions next) {
        return !current.quality().equals(next.quality()) || !current.speed().equals(next.speed())
                || current.tileColumnsLog2() != next.tileColumnsLog2()
                || current.tileRowsLog2() != next.tileRowsLog2() || threads(current) != threads(next)
                || current.screenContent() != next.screenContent();
    }

    /**
     * Changes the picture size; the pictures passed to {@link #encode} from now on must have it.
     *
     * <p>In the real-time and good-quality usages, a size no larger in either dimension than the
     * size of the stream's sequence header continues the stream without a key frame: the frames
     * signal their size in their headers and the first frame of the new size predicts from the
     * references of the old size with scaled motion compensation, unless a reference is more than
     * twice the new size or less than a sixteenth of it, which makes it a key frame. A larger size,
     * and every change in the intra-only usage, codes the next frame as a key frame with a new
     * sequence header. With spatial layers, every change codes the next frame as a key frame with a
     * new sequence header, the layers scaled from the new size. Every frame is shown at its coded
     * size. In the real-time usage the rate
     * control keeps what it learned: its buffer restarts at the optimal level, and its quantizer
     * history and rate model are rescaled for the new size.
     *
     * <p>In the good-quality usage the pictures already in the lookahead are coded at the old size:
     * the frame group they belong to ends before the first picture of the new size, which starts a
     * new group. The packets keep display order, and the change costs no flush.
     *
     * @param width the new width
     * @param height the new height
     * @throws IllegalArgumentException if a dimension is not positive
     * @throws IllegalStateException if the encoder is closed
     * @throws MediaException.LimitExceeded if the picture exceeds the options' limits
     */
    public void reconfigure(int width, int height) throws MediaException.LimitExceeded {
        checkOpen();
        if (width == this.width && height == this.height) {
            return;
        }
        if (engine instanceof Av1GoodEncoder good) {
            checkSize(width, height, options);
            good.resize(width, height);
        } else if (engine instanceof Av1RtEncoder realtime) {
            checkSize(width, height, options);
            if (!realtime.resize(width, height)) {
                var next = (Av1RtEncoder) newRealtime(width, height, options);
                next.inheritRateControl(realtime);
                realtime.close();
                engine = next;
            }
        } else if (engine instanceof Av1SvcEncoder svc) {
            var next = newRealtime(width, height, options);
            svc.close();
            engine = next;
        } else {
            var next = newStill(width, height, options);
            engine.close();
            engine = next;
        }
        this.width = width;
        this.height = height;
        apply(options);
    }

    /**
     * {@return a snapshot of the encoder's statistics}
     */
    public Av1EncoderStats stats() {
        return switch (engine) {
            case Av1GoodEncoder good -> new Av1EncoderStats(clock.framesEncoded(), clock.keyFramesEncoded(), 0,
                    clock.bytesEncoded(), clock.lastFrameBytes(), good.lastQindex(), good.lastKeyFrame(), 0, 0);
            case StillFrameEncoder _ -> new Av1EncoderStats(clock.framesEncoded(), clock.keyFramesEncoded(),
                    clock.framesDropped(), clock.bytesEncoded(), clock.lastFrameBytes(),
                    DequantTables.qualityToQindex(options.quality().orElseThrow()), clock.framesEncoded() > 0, 0, 0);
            case Av1RtEncoder realtime -> new Av1EncoderStats(clock.framesEncoded(), clock.keyFramesEncoded(),
                    clock.framesDropped(), clock.bytesEncoded(), clock.lastFrameBytes(), realtime.lastQindex(),
                    realtime.lastKeyFrame(), realtime.lastTemporalId(), realtime.bufferLevel());
            case Av1SvcEncoder svc -> new Av1EncoderStats(clock.framesEncoded(), clock.keyFramesEncoded(),
                    clock.framesDropped(), clock.bytesEncoded(), clock.lastFrameBytes(), svc.lastQindex(),
                    svc.lastKeyFrame(), svc.lastTemporalId(), svc.bufferLevel());
        };
    }

    /**
     * {@inheritDoc}
     * <p>Closing twice has no effect.
     */
    @Override
    public void close() {
        if (!closed) {
            closed = true;
            engine.close();
        }
    }
}
