package com.github.auties00.smalt.video;

import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.track.Packet;

/**
 * Decodes the packets of one video track into pictures, in presentation order.
 *
 * <p>Packets are passed in decoding order to {@link #decode(Packet)}, and the frames that became due are taken with
 * {@link #poll()} until it returns {@code null}. Codecs with frame reordering (B-frames) hold pictures back until they
 * are due, so a packet may yield no frame or several. After the last packet, {@link #finish()} makes the held pictures
 * due:
 * {@snippet :
 * for (var packet = demuxer.read(); packet != null; packet = demuxer.read()) {
 *     decoder.decode(packet);
 *     for (var frame = decoder.poll(); frame != null; frame = decoder.poll()) {
 *         show(frame);
 *     }
 * }
 * decoder.finish();
 * for (var frame = decoder.poll(); frame != null; frame = decoder.poll()) {
 *     show(frame);
 * }
 * }
 *
 * <p>The output of one call to {@code decode} or {@code finish} is <em>drained</em> once a poll returns {@code null} or
 * throws a {@link MediaException}. Calling either before that is an error even when no frame is left, so that a loop
 * that polls too little fails on its first packets. The frames a corrupt packet still makes due are returned first, and
 * the poll that follows them throws. A poll that throws ends the output of its packet, and the next poll returns
 * {@code null}; pictures held back for reordering stay held.
 *
 * <p>Frames come in presentation order with the timestamps of the packets they were coded in. The picture of each
 * {@link VideoFrame} is recycled by the decoder and valid only until the next call to {@code poll}, {@code decode},
 * {@code finish} or {@code close}. The caller must not modify it: the decoder may predict later pictures from it.
 *
 * <p>After {@link MediaException.Malformed} the decoder stays usable and goes on with the next packet it can decode;
 * after any other {@code MediaException} its later output is unspecified.
 *
 * <p>A call that decodes ({@code decode}, a poll, {@code finish}) answers an interrupt of its thread: it checks
 * the interrupt status when it starts and at every unit of work inside it (a row or tile of a picture, a picture,
 * a block of samples); once it sees the interrupt, the decoder's worker threads stop at their next unit, the call
 * waits for them and throws {@link InterruptedException} with the interrupt status clear, so nothing the call
 * started still runs when it returns. An interrupted call has no effect: the decoder is exactly as it was before
 * the call (the packet was not taken, no output became due), so the caller may make the same call again and gets
 * the same output, bit for bit, as without the interrupt, go on with other calls, or close the decoder. An interrupt
 * that arrives after the last check of a call lets it complete with the interrupt status still set, so that the
 * next call throws at its start.
 *
 * @implSpec
 * Implementations must raise {@link MediaException.Malformed} for a corrupt packet rather than any unchecked runtime
 * exception, from {@code decode} or from the poll that reaches the damage, and must check every coded picture size
 * against the limits they were created with before allocating. They may read the packet's array until its output is
 * drained, and must not retain it longer unless they copied it. They must check the interrupt status at the start of
 * every method that declares {@link InterruptedException} and at every unit of work, leave the decoder unchanged
 * when they throw it, and have no thread of theirs running for the call by then.
 */
public interface VideoDecoder extends AutoCloseable {
    /**
     * Takes the next packet, whose frames {@link #poll()} then returns.
     *
     * <p>The packet's data must stay unchanged until its output is drained. A packet this method rejects with an
     * exception makes no frame due.
     *
     * @param packet the next packet in decoding order
     * @throws IllegalStateException if the output of the previous call is not drained, or {@link #finish()} ran and
     * the decoder does not document that it takes another stream
     * @throws MediaException.Malformed if the packet is corrupt
     * @throws MediaException.Unsupported if the packet uses a coding tool this decoder lacks
     * @throws MediaException.LimitExceeded if the coded picture exceeds the decoder's limits
     * @throws MediaException if the packet cannot be decoded
     * @throws InterruptedException if the thread is interrupted
     */
    void decode(Packet packet) throws MediaException, InterruptedException;

    /**
     * Returns the next frame that is due, decoding it first when it is not decoded yet.
     *
     * @return the frame, its picture valid until the next call on this decoder that decodes, finishes, polls or
     * closes, or {@code null} when nothing is due until the next packet
     * @throws MediaException.Malformed if the packet is corrupt
     * @throws MediaException.Unsupported if the packet uses a coding tool this decoder lacks
     * @throws MediaException.LimitExceeded if the coded picture exceeds the decoder's limits
     * @throws MediaException if the packet cannot be decoded
     * @throws InterruptedException if the thread is interrupted
     */
    VideoFrame poll() throws MediaException, InterruptedException;

    /**
     * Ends the stream after the last packet, which makes every picture the decoder still holds due.
     *
     * @throws IllegalStateException if the output of the previous call is not drained
     * @throws MediaException if the held pictures cannot be decoded
     * @throws InterruptedException if the thread is interrupted
     */
    void finish() throws MediaException, InterruptedException;

    /**
     * Releases the decoder's resources, including any worker threads.
     *
     * <p>The default implementation holds none and does nothing.
     */
    @Override
    default void close() {
    }
}
