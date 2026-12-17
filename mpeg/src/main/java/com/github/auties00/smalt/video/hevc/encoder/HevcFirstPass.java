package com.github.auties00.smalt.video.hevc.encoder;

import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.internal.task.ParallelBands;
import com.github.auties00.smalt.video.FrameSideData;
import com.github.auties00.smalt.video.VideoFrame;
import com.github.auties00.smalt.video.h264.encoder.internal.PassRecords;
import com.github.auties00.smalt.video.hevc.encoder.internal.EncoderEngine;
import com.github.auties00.smalt.video.hevc.encoder.internal.EncoderSettings;

import java.util.Objects;

/**
 * Runs the first pass of a two-pass HEVC encode: codes every picture of a video quickly and produces the
 * {@link HevcFirstPassStats} that the second pass, an {@link HevcEncoder} configured with
 * {@link HevcEncoderOptions.Builder#firstPassStats(HevcFirstPassStats)}, reads to spend its bitrate over the
 * whole video.
 *
 * <p>The first pass codes the pictures as an {@link HevcEncoder} with the same options would, with the same
 * picture types, IDR placement and B picture structure, but with the motion search and mode decision of
 * {@link HevcEncoderSpeed#FASTEST}, and records the type, quantizer and size of every picture; it produces no
 * stream. Pass the same pictures, in the same order and with the same timestamps, to both passes. The
 * statistics do not depend on {@link HevcEncoderOptions#threads()}. Instances are not thread-safe.
 *
 * @apiNote A two-pass encode spends its bits where the video needs them, which a single pass can only estimate
 * picture by picture, and hits a target size; it suits files whose pictures can be read twice. The first pass
 * costs about as much as a single pass at {@link HevcEncoderSpeed#FASTEST}.
 */
public final class HevcFirstPass {
    private final EncoderSettings settings;

    private final PassRecords.Recorder recorder = new PassRecords.Recorder();

    private final EncoderEngine engine;

    /**
     * The statistics once {@link #finish()} ended the pass, or {@code null} before.
     */
    private HevcFirstPassStats stats;

    /**
     * Constructs the first pass of a video.
     *
     * @param width the picture width in pixels, from 1 to 16888
     * @param height the picture height in pixels, from 1 to 16888
     * @param options the options of the second pass; any {@linkplain HevcEncoderOptions#firstPassStats() first
     * pass statistics} they hold are ignored
     * @throws IllegalArgumentException if the size is out of range or exceeds every HEVC level, the level of the
     * options is too small for the stream, or the options do not code a lossy
     * {@link HevcRateControl#AVERAGE_BITRATE} stream of moving pictures outside
     * {@linkplain HevcEncoderOptions#realtime() real-time} mode, or the
     * {@linkplain HevcEncoderOptions#hrd() hypothetical reference decoder} they signal gets a rate or buffer that
     * {@link HevcEncoder#HevcEncoder(int, int, HevcEncoderOptions)} rejects
     * @throws MediaException.LimitExceeded if the picture exceeds the options' limits
     */
    public HevcFirstPass(int width, int height, HevcEncoderOptions options) throws MediaException.LimitExceeded {
        Objects.requireNonNull(options, "options");
        if (options.rateControl() != HevcRateControl.AVERAGE_BITRATE || options.realtime() || options.lossless()
                || options.profile().stillPicture()) {
            throw new IllegalArgumentException("a two-pass encode needs lossy AVERAGE_BITRATE rate control of moving "
                    + "pictures outside real-time mode");
        }
        var first = options.toBuilder().singlePass().speed(HevcEncoderSpeed.FASTEST).build();
        this.settings = EncoderSettings.of(width, height, first, null, recorder);
        this.engine = new EncoderEngine(settings);
    }

    /**
     * Codes the next picture of the video.
     *
     * @param frame the next frame in presentation order; a frame without a timestamp follows the previous one by
     * the nominal frame duration
     * @throws IllegalArgumentException if the picture size differs from the pass's or the timestamp does not
     * increase
     * @throws IllegalStateException if {@link #finish()} ended the pass
     * @throws MediaException.Unsupported if the picture has no form the encoder codes, such as ink
     * separations or Y'CbCr samples whose matrix has no fixed-point coefficients
     * @throws InterruptedException if the thread is interrupted
     */
    public void add(VideoFrame frame) throws MediaException.Unsupported, InterruptedException {
        Objects.requireNonNull(frame, "frame");
        if (stats != null) {
            throw new IllegalStateException("the first pass is finished");
        }
        ParallelBands.checkStop();
        engine.encode(frame.picture(), frame.pts(), Math.max(0, frame.duration()), FrameSideData.NONE, _ -> {
            // the packets of a first pass are discarded
        });
    }

    /**
     * Ends the pass and returns the statistics of the pictures it was given.
     *
     * <p>The pictures still held for B pictures are coded first; when the thread is interrupted, a later call goes on
     * with those left. Later calls return the same statistics.
     *
     * @return the statistics
     * @throws InterruptedException if the thread is interrupted
     */
    public HevcFirstPassStats finish() throws InterruptedException {
        ParallelBands.checkStop();
        if (stats == null) {
            while (engine.finish(_ -> {
            })) {
                // the packets of a first pass are discarded
            }
            engine.close();
            stats = new HevcFirstPassStats(settings.inputWidth(), settings.frameHeight(), recorder.finish());
        }
        return stats;
    }
}
