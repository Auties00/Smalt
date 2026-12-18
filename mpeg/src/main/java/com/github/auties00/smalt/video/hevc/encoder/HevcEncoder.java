package com.github.auties00.smalt.video.hevc.encoder;

import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.internal.codec.EncoderCheckpoints;
import com.github.auties00.smalt.internal.task.ParallelBands;
import com.github.auties00.smalt.track.Codec;
import com.github.auties00.smalt.track.Packet;
import com.github.auties00.smalt.track.Rational;
import com.github.auties00.smalt.video.VideoEncoder;
import com.github.auties00.smalt.video.VideoFrame;
import com.github.auties00.smalt.video.hevc.encoder.internal.EncoderEngine;
import com.github.auties00.smalt.video.hevc.encoder.internal.EncoderSettings;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Objects;
import java.util.Optional;

/**
 * Encodes pictures into an HEVC / H.265 elementary stream.
 *
 * <p>The stream has the {@linkplain HevcEncoderOptions#profile() profile}, {@linkplain HevcEncoderOptions#bitDepth()
 * bit depth}, {@linkplain HevcEncoderOptions#chromaFormat() chroma format}, level and rate control mode of its {@link
 * HevcEncoderOptions}, 64x64 coding tree blocks and, by default, one slice per picture whose rows of coding tree
 * blocks are wavefront substreams, so that decoders may decode them in parallel; the options may divide pictures
 * into {@linkplain HevcEncoderOptions#slices() slices} and {@linkplain HevcEncoderOptions#tileRows() tiles}, enable
 * {@linkplain HevcEncoderOptions#asymmetricPartitions() asymmetric motion partitions},
 * {@linkplain HevcEncoderOptions#scalingLists() scaling lists} and
 * {@linkplain HevcEncoderOptions#weightedPrediction() weighted prediction}, code
 * {@linkplain HevcEncoderOptions#temporalLayers() temporal layers} or
 * {@linkplain HevcEncoderOptions#intraRefresh() periodic intra refresh}, signal a
 * {@linkplain HevcEncoderOptions#hrd() hypothetical reference decoder}, and make the encode the second pass of a
 * {@linkplain HevcFirstPass two-pass} encode. The deblocking filter and the sample adaptive offset are on, except in a
 * {@linkplain HevcEncoderOptions#lossless() lossless} stream, whose coding units all bypass the transform and
 * quantization. Without {@linkplain HevcEncoderOptions#bFrames() B pictures} the encoder codes I and
 * P pictures only: every packet's presentation and decoding timestamps are equal and each input frame produces its
 * packet before {@link #encode(VideoFrame)} returns. With B pictures it holds each group of frames until the
 * frame after them arrives, codes that one first as a P picture and the group after it, so packets leave in decoding
 * order with a decoding timestamp before the presentation timestamp, and {@link #finish()} codes what is still
 * held. No frame is ever dropped. In the {@link HevcPacketFormat#LENGTH_PREFIXED} format, packets hold the frame's NAL
 * units, each preceded by its four-byte big-endian length, and parameter sets travel out of band in {@link
 * #codecConfig()}, an {@code HEVCDecoderConfigurationRecord} with a four-byte NAL length size. In the {@link
 * HevcPacketFormat#ANNEX_B} format, packets are Annex B access units with four-byte start codes, every IDR access unit
 * (and the first picture of every intra refresh cycle) starts with the video, sequence and picture parameter sets,
 * and {@link #codecConfig()} is empty; a stream that signals a hypothetical reference decoder starts every access
 * unit with an access unit delimiter instead and carries the parameter sets in both formats:
 * {@snippet :
 * IDR packet:     00 00 00 01 40 01 <VPS> 00 00 00 01 42 01 <SPS> 00 00 00 01 44 01 <PPS>
 *                 00 00 00 01 26 01 <IDR slice>
 * P or B packet:  00 00 00 01 02 01 <slice>       (00 00 00 01 00 01 <slice> when no picture references it) } The first
 * packet, every packet after {@link #requestKeyframe()}, every {@code keyframeInterval}-th packet and the first packet
 * of a detected scene change (neither of the last two with intra refresh) are IDR access units flagged as key frames;
 * packets no later picture references are flagged discardable. A {@linkplain HevcEncoderOptions#pictureHash() decoded
 * picture hash} follows each picture's slices in a suffix SEI message, and the mastering display and content light
 * level of the {@linkplain HevcEncoderOptions#color() color description} precede the slices of every IDR picture in a
 * prefix SEI message. The {@linkplain VideoFrame#sideData() side data} of a frame travels in a prefix SEI message of
 * its picture: its {@linkplain com.github.auties00.smalt.video.FrameSideData#closedCaptions() closed captions} as ATSC
 * A/53 {@code cc_data} in registered user data, at most 31 constructs per message, its {@linkplain
 * com.github.auties00.smalt.video.FrameSideData#framePacking() frame packing arrangement} and its {@linkplain
 * com.github.auties00.smalt.video.FrameSideData#orientation() display orientation}, both of which apply to that frame
 * only, its {@linkplain com.github.auties00.smalt.video.FrameSideData#hdr10Plus() HDR10+ metadata}, {@linkplain
 * com.github.auties00.smalt.video.FrameSideData#activeFormat() active format} and {@linkplain
 * com.github.auties00.smalt.video.FrameSideData#barData() bar data} as registered user data, and its {@linkplain
 * com.github.auties00.smalt.video.FrameSideData#timecodes() time codes} in a time code message; its {@linkplain
 * com.github.auties00.smalt.video.FrameSideData#dolbyVisionRpu() Dolby Vision reference processing unit} follows
 * the picture's slices as the last NAL unit of its access unit (type 62), as Dolby Vision profiles 8.1 and 8.4 carry
 * it. The other entries are not coded.
 *
 * <p>{@linkplain HevcEncoderOptions#fieldOrder() Interlaced} frames are coded as two field pictures each, in the
 * field order, so that the encoder emits two packets per frame: the first field's, stamped with the frame's
 * timestamp, and the second field's, stamped half the frame's duration (or of the nominal frame duration) later,
 * the frame's duration divided between them. Each field picture carries a picture timing SEI message with its
 * parity, the frame's caption data, HDR10+ metadata, active format, bar data, time codes and Dolby Vision unit go
 * with the first field and its frame packing arrangement and orientation with both, and only a first field is an
 * IDR picture.
 *
 * <p>Frames may be given in any {@link com.github.auties00.smalt.image.Picture} representation of exactly the encoder's
 * size. Y'CbCr samples of the stream's chroma format and depth are coded as they are; other Y'CbCr layouts are
 * resampled to the stream's chroma format and other depths are scaled to the stream's without converting their range or
 * matrix (the stream signals the configured ones, so Y'CbCr input is expected to use them); RGB is converted with the
 * configured color matrix and range, ignoring alpha. Timestamps are in {@link #timeBase()} units and must increase; a
 * frame whose timestamp is {@link Packet#NO_TIMESTAMP} is placed one nominal frame after the previous one. In {@link
 * HevcEncoderOptions#realtime()} mode a timestamp that does not increase is accepted: the packet is stamped one time
 * base unit after the previous one.
 *
 * <p>The reconstruction of every picture equals the output of a conforming decoder of the stream, which a
 * decoder can check against the decoded picture hash. The output depends only on the picture size, the
 * options apart from the thread count, and the input: every thread count produces the same stream.
 *
 * <p>Instances are not thread-safe, except {@link #requestKeyframe()}, {@link #setTargetBitrate(long)} and
 * {@link #stats()}, which may be called from any thread, also while another thread encodes a frame.
 *
 * @implNote This implementation reuses the normative processes of its HEVC decoder (intra and inter prediction,
 * the inverse transform, motion vector prediction, the deblocking filter and the sample adaptive offset) to
 * reconstruct what it codes. The arithmetic coder, its bit estimates, the quantization with sign data hiding and
 * the sample adaptive offset decision follow the HM reference encoder in the ports named in the headers of the
 * internal files, and the Lagrange multipliers HM's configurations; the mode decision, the motion search and the
 * rate control are Smalt's own.
 */
public final class HevcEncoder implements VideoEncoder {
    static {
        EncoderCheckpoints.register(HevcEncoder.class, encoder -> ((HevcEncoder) encoder).checkpoint());
    }

    private final HevcEncoderOptions options;

    private final EncoderSettings settings;

    private final EncoderEngine engine;

    /**
     * The complete packets not polled yet.
     */
    private final ArrayDeque<Packet> packets = new ArrayDeque<>();

    /**
     * Whether {@link #finish()} ran and the pictures still held are coded as they are polled.
     */
    private boolean finishing;

    /**
     * Constructs an encoder for a picture size with {@link HevcEncoderOptions#defaults()}.
     *
     * <p>Odd sizes are handled as {@link #HevcEncoder(int, int, HevcEncoderOptions)} describes.
     *
     * @param width the picture width in pixels, from 1 to 16888
     * @param height the picture height in pixels, from 1 to 16888
     * @throws IllegalArgumentException if the size is out of range or exceeds every HEVC level
     * @throws MediaException.LimitExceeded if the picture exceeds the default limits
     */
    public HevcEncoder(int width, int height) throws MediaException.LimitExceeded {
        this(width, height, HevcEncoderOptions.defaults());
    }

    /**
     * Constructs an encoder for a picture size.
     *
     * <p>Any positive size is accepted. The coded picture is rounded up to whole 8x8 coding blocks and the
     * conformance window restores the display size, in units of the chroma subsampling: a side that the chroma
     * format halves (both for 4:2:0, the width for 4:2:2) and that is not even is displayed rounded up to the next
     * even number, the extra column or row repeating the last one; 4:4:4 keeps the exact size.
     *
     * @param width the picture width in pixels, from 1 to 16888
     * @param height the picture height in pixels, from 1 to 16888, and even for interlaced frames, whose fields
     * are coded at half the height
     * @param options the encoder settings
     * @throws IllegalArgumentException if the size is out of range or exceeds every HEVC level, the level of
     * the options is too small for the picture size and frame rate, the frames are interlaced and their height
     * is odd, the tile grid has columns narrower than 256 samples or more rows than the picture has rows of coding
     * tree blocks, the level of the options does not allow its tiles or slices, the temporal layers need more
     * decoded pictures than the level allows, the {@linkplain HevcEncoderOptions#hrd() hypothetical reference
     * decoder}'s buffer lasts less than two picture periods or longer than 2^24 periods of the 90 kHz clock, or
     * the {@linkplain HevcEncoderOptions#firstPassStats() first pass statistics} were measured at another size
     * @throws MediaException.LimitExceeded if the picture exceeds the options' limits
     */
    public HevcEncoder(int width, int height, HevcEncoderOptions options) throws MediaException.LimitExceeded {
        this.options = Objects.requireNonNull(options, "options");
        var stats = options.firstPassStats().orElse(null);
        if (stats != null && (stats.width() != width || stats.height() != height)) {
            throw new IllegalArgumentException("first pass statistics measured at " + stats.width() + "x"
                    + stats.height() + " do not fit an encoder of " + width + "x" + height);
        }
        this.settings = EncoderSettings.of(width, height, options, stats == null ? null : stats.records(), null);
        this.engine = new EncoderEngine(settings);
    }

    /**
     * {@return the options this encoder was constructed with}
     */
    public HevcEncoderOptions options() {
        return options;
    }

    /**
     * Returns the encoding engine; a test hook for this package.
     *
     * @return the engine
     */
    EncoderEngine engine() {
        return engine;
    }

    @Override
    public Codec codec() {
        return Codec.HEVC;
    }

    @Override
    public int width() {
        return settings.inputWidth();
    }

    @Override
    public int height() {
        return settings.frameHeight();
    }

    @Override
    public Rational timeBase() {
        return options.timeBase();
    }

    /**
     * {@inheritDoc}
     *
     * @return the {@code HEVCDecoderConfigurationRecord} holding the video, sequence and picture parameter sets
     * and, when the color description carries high-dynamic-range metadata, its SEI message, a fresh copy on
     * every call, or empty for {@link HevcPacketFormat#ANNEX_B} packets, which carry the parameter sets in band
     */
    @Override
    public Optional<byte[]> codecConfig() {
        if (options.packetFormat() == HevcPacketFormat.ANNEX_B) {
            return Optional.empty();
        }
        return Optional.of(engine.configurationRecord());
    }

    /**
     * {@inheritDoc}
     *
     * <p>Every call codes at most one picture, or two for an interlaced frame. Without B pictures the encoder so
     * completes exactly one packet per picture before this method returns. With B pictures it completes none until a
     * group of pictures is complete; the calls that follow code its pictures one by one while they take the frames of
     * the next group, so that the encoder holds at most {@link HevcEncoderOptions#bFrames()} frames, and
     * {@link #finish()} completes the rest.
     *
     * @param frame the next frame in presentation order
     * @throws IllegalArgumentException if the picture size differs from the encoder's or, outside
     * {@link HevcEncoderOptions#realtime()} mode, the timestamp does not increase
     * @throws IllegalStateException if the encoder is closed, or the profile is a still picture profile and
     * the stream already holds its picture
     * @throws MediaException.Unsupported if the picture has no form the encoder codes, such as ink separations or
     * Y'CbCr samples whose matrix has no fixed-point coefficients
     * @throws MediaException.CapacityExceeded if a frame the call codes exceeds a size the coding format can hold
     * @throws InterruptedException if the thread is interrupted
     */
    @Override
    public void encode(VideoFrame frame)
            throws MediaException.Unsupported, MediaException.CapacityExceeded, InterruptedException {
        Objects.requireNonNull(frame, "frame");
        ParallelBands.checkStop();
        engine.encode(frame.picture(), frame.pts(), Math.max(0, frame.duration()), frame.sideData(), packets::add);
        finishing = false;
    }

    /**
     * {@inheritDoc}
     *
     * <p>After {@link #finish()}, each poll codes the next picture still held, so that the counters of
     * {@link #stats()} are those of the packet polled last.
     *
     * @throws MediaException.CapacityExceeded if a frame the call codes exceeds a size the coding format can hold
     * @throws InterruptedException if the thread is interrupted
     */
    @Override
    public Packet poll() throws MediaException.CapacityExceeded, InterruptedException {
        ParallelBands.checkStop();
        var packet = packets.poll();
        if (packet == null && finishing) {
            finishing = engine.finish(packets::add);
            packet = packets.poll();
        }
        return packet;
    }

    /**
     * {@inheritDoc}
     *
     * <p>Codes the frames still held, those of an incomplete group of B pictures with the last of them as a P
     * picture, one by one as they are polled. Without B pictures the encoder holds none. Later frames continue the
     * stream.
     *
     * @throws MediaException.CapacityExceeded if a frame the call codes exceeds a size the coding format can hold
     * @throws InterruptedException if the thread is interrupted
     */
    @Override
    public void finish() throws MediaException.CapacityExceeded, InterruptedException {
        ParallelBands.checkStop();
        finishing = engine.finish(packets::add);
    }

    /**
     * Records the whole state for a writer that takes a finish back: the engine, the packets not polled and whether
     * the held pictures are coded as they are polled.
     *
     * @return the checkpoint, whose restore may run more than once
     */
    private EncoderCheckpoints.Checkpoint checkpoint() {
        var coder = engine.checkpoint();
        var queued = new ArrayList<>(packets);
        var finishing = this.finishing;
        return () -> {
            coder.run();
            packets.clear();
            packets.addAll(queued);
            this.finishing = finishing;
        };
    }

    /**
     * Makes the next frame given to {@link #encode} an IDR picture, so a receiver that lost packets can resume
     * decoding from it.
     *
     * <p>This method may be called from any thread. A request is never lost: when it arrives while a frame is
     * being given to the encoder, either that frame is an IDR picture or the next frame is. Several requests
     * before the next frame produce one IDR picture. The frames held for B pictures are coded before it.
     */
    @Override
    public void requestKeyframe() throws MediaException.Unsupported {
        engine.requestKeyframe();
    }

    /**
     * Changes the target bitrate from the next frame on, for example when a congestion controller reports a new
     * estimate.
     *
     * <p>This method may be called from any thread, also while another thread encodes a frame; the frame being
     * encoded keeps the previous target, and when several calls arrive before the next frame, the last one wins.
     * The buffering verifier keeps its duration and the maximum bitrate keeps its ratio to the bitrate.
     *
     * @param bitsPerSecond the new target bitrate in bits per second, from 1 to {@link Integer#MAX_VALUE}
     * @throws IllegalArgumentException if {@code bitsPerSecond} is not positive or exceeds
     * {@link Integer#MAX_VALUE}
     * @throws IllegalStateException if the encoder uses {@link HevcRateControl#CONSTANT_QUALITY}, a still picture
     * profile or {@linkplain HevcEncoderOptions#lossless() lossless} coding, or signals a
     * {@linkplain HevcEncoderOptions#hrd() hypothetical reference decoder}, whose parameters are fixed
     */
    @Override
    public void setTargetBitrate(long bitsPerSecond) throws MediaException.Unsupported {
        if (bitsPerSecond <= 0 || bitsPerSecond > Integer.MAX_VALUE) {
            throw new IllegalArgumentException("bitrate must be between 1 and " + Integer.MAX_VALUE + ", got "
                    + bitsPerSecond);
        }
        if (options.rateControl() == HevcRateControl.CONSTANT_QUALITY || options.profile().stillPicture()
                || options.lossless()) {
            throw new IllegalStateException("a constant quality, still picture or lossless encoder has no target "
                    + "bitrate");
        }
        if (options.hrd()) {
            throw new IllegalStateException("the hypothetical reference decoder of the stream fixes its bitrate");
        }
        engine.setTargetBitrate(bitsPerSecond);
    }

    /**
     * Returns the encoder's counters.
     *
     * <p>This method may be called from any thread; while another thread encodes a frame, the counters may be
     * read in the middle of their update, each being exact for some recent frame.
     *
     * @return a snapshot of the counters
     */
    public HevcEncoderStats stats() {
        return new HevcEncoderStats(engine.frameCount(), engine.keyframeCount(), engine.keyframeRequestCount(),
                engine.byteCount(), engine.lastQp(), engine.targetBitrate());
    }

    /**
     * {@inheritDoc}
     *
     * <p>The encoder cannot be used afterwards; frames still held are dropped unless {@link #finish()}
     * was called. It holds no threads between calls, so closing it releases no thread.
     */
    @Override
    public void close() {
        engine.close();
    }
}
