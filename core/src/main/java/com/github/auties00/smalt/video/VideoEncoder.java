package com.github.auties00.smalt.video;

import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.track.Codec;
import com.github.auties00.smalt.track.Packet;
import com.github.auties00.smalt.track.Rational;

import java.util.Optional;

/**
 * Encodes pictures into the packets of one video track.
 *
 * <p>Frames are passed in presentation order to {@link #encode(VideoFrame)} with timestamps in {@link #timeBase()}
 * units; {@link #poll()} returns the packets in decoding order, carrying both timestamps. An encoder that looks ahead
 * or reorders holds frames back, so a frame may complete no packet or several. {@link #finish()} completes every
 * delayed packet once the input ends:
 * {@snippet :
 * encoder.encode(frame);
 * for (var packet = encoder.poll(); packet != null; packet = encoder.poll()) {
 *     muxer.writePacket(packet);
 * }
 * }
 *
 * <p>The caller owns the packets it polls: the encoder never changes or reuses them. Packets not polled yet wait in
 * the encoder, in order, while more frames are encoded.
 *
 * <p>A call that encodes ({@code encode}, {@code poll}, {@code finish}) answers an interrupt of its thread: it checks
 * the interrupt status when it starts and at every unit of work inside it (a row or tile of a picture, a picture of
 * a group, a block of samples); once it sees the interrupt, the encoder's worker threads stop at their next unit,
 * the call waits for them and throws {@link InterruptedException} with the interrupt status clear, so nothing the
 * call started still runs when it returns. An interrupted {@code encode} or {@code poll} has no effect: the encoder
 * is exactly as it was before the call (the input was not taken, nothing was queued, rate control and reference
 * pictures are unchanged), so the caller may make the same call again and gets the same packets, byte for byte, as
 * without the interrupt, go on with other calls, or close the encoder. {@code finish} codes the input it holds one
 * picture or frame at a time: an interrupted {@code finish} keeps the packets it completed queued for {@code poll},
 * and calling {@code finish} again goes on with the rest. An interrupt that arrives after the last check of a call
 * lets it complete with the interrupt status still set, so that the next call throws at its start.
 *
 * <p>A call that fails with a {@link MediaException} has no effect either. {@link MediaException.Unsupported} is about
 * the picture of that call, which was not taken: the caller may convert it
 * ({@link com.github.auties00.smalt.image.ops.ImageOps}) or go on with the next one.
 * {@link MediaException.CapacityExceeded} is about the coded form of a picture, whose size depends on its content, so
 * no check ahead of the call finds it; few formats have a limit a real picture reaches (a partition of a VP8 frame
 * holds 512 KiB or 16 MiB). When that picture is one an earlier call gave, which the encoder held back, the encoder
 * drops it, the only effect of the failed call: the stream goes on without that frame, and the same call made again
 * takes its input.
 *
 * @implSpec
 * Implementations must accept pictures of exactly {@link #width()} by {@link #height()} pixels in
 * any {@link com.github.auties00.smalt.image.Picture} representation, converting color as
 * needed, and must not retain the frame after {@link #encode(VideoFrame)} returns unless they
 * copied it. They must check the interrupt status at the start of every method that declares
 * {@link InterruptedException} and at every unit of work, keep the effect of an interrupted or failed call as
 * described above, and have no thread of theirs running for the call when they throw it.
 */
public interface VideoEncoder extends AutoCloseable {
    /**
     * Returns the coding format produced.
     *
     * @return the codec
     */
    Codec codec();

    /**
     * Returns the coded width.
     *
     * @return the width in pixels
     */
    int width();

    /**
     * Returns the coded height.
     *
     * @return the height in pixels
     */
    int height();

    /**
     * Returns the unit of the timestamps of accepted frames and produced packets.
     *
     * @return the time base
     */
    Rational timeBase();

    /**
     * Returns the out-of-band decoder configuration a container must store for this stream.
     *
     * @return the configuration in the form described by
     *         {@link com.github.auties00.smalt.track.Track#codecConfig()}, or empty when
     *         the codec needs none
     */
    Optional<byte[]> codecConfig();

    /**
     * Encodes one frame; {@link #poll()} then returns the packets that became complete.
     *
     * @param frame the next frame in presentation order
     * @throws IllegalArgumentException if the picture size differs from the encoder's
     * @throws IllegalStateException if {@link #finish()} ran and the encoder does not document that it goes on
     * @throws MediaException.Unsupported if the picture has no form the encoder codes, such as ink separations or
     * Y'CbCr samples whose matrix has no fixed-point coefficients
     * @throws MediaException.CapacityExceeded if a frame the call codes exceeds a size the coding format can hold
     * @throws InterruptedException if the thread is interrupted
     */
    void encode(VideoFrame frame)
            throws MediaException.Unsupported, MediaException.CapacityExceeded, InterruptedException;

    /**
     * Returns the next packet that is complete, in decoding order.
     *
     * @return the packet, which the caller owns, or {@code null} when the encoder needs more frames
     * @throws MediaException.CapacityExceeded if a frame the call codes exceeds a size the coding format can hold
     * @throws InterruptedException if the thread is interrupted
     */
    Packet poll() throws MediaException.CapacityExceeded, InterruptedException;

    /**
     * Ends the stream after the last frame: completes every packet the encoder still holds, which {@link #poll()} then
     * returns. An encoder may code the pictures it holds as they are polled, so poll until {@code null}.
     *
     * @throws MediaException.CapacityExceeded if a frame the call codes exceeds a size the coding format can hold
     * @throws InterruptedException if the thread is interrupted
     */
    void finish() throws MediaException.CapacityExceeded, InterruptedException;

    /**
     * Requests that the next frame passed to {@link #encode(VideoFrame)} be coded as a
     * keyframe, from which a decoder can start without any earlier packet.
     *
     * <p>Requests made before that frame is encoded collapse into one keyframe. An encoder whose
     * every frame is a keyframe accepts the request and changes nothing.
     *
     * @implSpec The default implementation throws {@link MediaException.Unsupported}; an
     * implementation that can force keyframes overrides it.
     * @throws MediaException.Unsupported if the encoder cannot force a keyframe
     */
    default void requestKeyframe() throws MediaException.Unsupported {
        throw new MediaException.Unsupported.Feature("keyframe request",
                codec().displayName() + " encoder cannot force a keyframe");
    }

    /**
     * Changes the target bitrate of the frames encoded from now on, without restarting the stream.
     *
     * <p>How quickly the coded rate follows the new target depends on the codec's rate control.
     *
     * @implSpec The default implementation throws {@link MediaException.Unsupported}; an
     * implementation that can retarget a running stream overrides it.
     * @param bitsPerSecond the new target, in bits per second; positive
     * @throws IllegalArgumentException if {@code bitsPerSecond} is not positive or the codec cannot
     * reach it
     * @throws IllegalStateException if the encoder runs without a target bitrate, for example in a
     * constant-quality mode
     * @throws MediaException.Unsupported if the encoder cannot change its bitrate while running
     */
    default void setTargetBitrate(long bitsPerSecond) throws MediaException.Unsupported {
        throw new MediaException.Unsupported.Feature("bitrate change",
                codec().displayName() + " encoder cannot change its bitrate while running");
    }

    /**
     * Releases the encoder's resources, including any worker threads.
     *
     * <p>The default implementation holds none and does nothing.
     */
    @Override
    default void close() {
    }
}
