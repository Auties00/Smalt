package com.github.auties00.smalt.audio;

import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.track.Packet;

/**
 * Decodes the packets of one audio track into planar float samples.
 *
 * <p>Packets are passed in decoding order to {@link #decode(Packet)}, and the blocks of samples each one yields are
 * taken with {@link #poll()} until it returns {@code null}; a packet may yield no block (while the decoder is
 * priming) or several. After the last packet, {@link #finish()} makes the blocks the decoder still holds due:
 * {@snippet :
 * for (var packet = demuxer.read(); packet != null; packet = demuxer.read()) {
 *     decoder.decode(packet);
 *     for (var block = decoder.poll(); block != null; block = decoder.poll()) {
 *         play(block);
 *     }
 * }
 * decoder.finish();
 * for (var block = decoder.poll(); block != null; block = decoder.poll()) {
 *     play(block);
 * }
 * }
 *
 * <p>The output of one call to {@code decode}, {@code finish} or {@link #conceal(int)} is <em>drained</em> once a poll
 * returns {@code null} or throws a {@link MediaException}. Calling any of the three before that is an error even when
 * no block is left, so that a loop that polls too little fails on its first packets. Blocks are produced as they are
 * polled: a packet whose third block is corrupt yields two blocks, and the third poll throws. A poll that throws ends
 * the output of its packet, and the next poll returns {@code null}.
 *
 * <p>The {@link AudioBuffer} a poll returns is owned and recycled by the decoder: it is valid only until the next call
 * to a poll method, {@code decode}, {@code conceal}, {@code finish} or {@code close}, so a caller that keeps samples
 * copies them.
 *
 * <p>After {@link MediaException.Malformed} the decoder stays usable and goes on with the next packet it can decode;
 * after any other {@code MediaException} its later output is unspecified.
 *
 * <p>A call that decodes ({@code decode}, a poll, {@code finish}, {@code conceal}) answers an interrupt of its thread:
 * it checks the interrupt status when it starts and at every unit of work inside it (a row or tile of a picture, a
 * picture, a block of samples); once it sees the interrupt, the decoder's worker threads stop at their next unit, the
 * call waits for them and throws {@link InterruptedException} with the interrupt status clear, so nothing the call
 * started still runs when it returns. An interrupted call has no effect: the decoder is exactly as it was before the
 * call (the packet was not taken, no output became due), so the caller may make the same call again and gets the same
 * output, bit for bit, as without the interrupt, go on with other calls, or close the decoder. An interrupt that
 * arrives after the last check of a call lets it complete with the interrupt status still set, so that the next call
 * throws at its start.
 *
 * <p>{@link #sampleRate()} and {@link #layout()} report the format of the first block; a stream
 * that changes format mid-way (a concatenated MP3, for example) is reported through the
 * {@link AudioBuffer#sampleRate()} and {@link AudioBuffer#layout()} of each block.
 *
 * <p>Decoders of codecs that code integer samples (FLAC, ALAC, integer PCM) also output those samples bit for bit
 * ({@link #pollIntegers()}), and decoders whose samples a double holds exactly also output 64-bit floats
 * ({@link #pollDoubles()}); the float output rounds samples wider than 24 bits. The blocks of a stream are all polled
 * in one of the three forms, except that concealed blocks exist as floats only.
 *
 * @implSpec
 * Implementations must raise {@link MediaException.Malformed} for a corrupt packet rather than any unchecked runtime
 * exception, from {@code decode} or from the poll that reaches the damage. They may read the packet's array until its
 * output is drained, and must not retain it longer unless they copied it. They must check the interrupt status at
 * the start of every method that declares {@link InterruptedException} and at every unit of work, leave the decoder
 * unchanged when they throw it, and have no thread of theirs running for the call by then.
 */
public interface AudioDecoder extends AutoCloseable {
    /**
     * Returns the sampling rate of the decoded output.
     *
     * @return the rate in hertz
     */
    int sampleRate();

    /**
     * Returns the channel layout of the decoded output.
     *
     * @return the layout
     */
    ChannelLayout layout();

    /**
     * Returns the coded channel each output channel of {@link #layout()} carries: the decoders of codecs that code
     * their channels in an order of their own (AAC, ALAC and Vorbis) reorder them to the WAVE order of their
     * speakers, and this order undoes that reordering.
     *
     * @implSpec The default implementation returns {@code 0, 1, ..., layout().channels() - 1}, for a decoder that
     * outputs its channels in coded order.
     * @return a new array holding, for every output channel, the index of the channel in the order the stream codes
     * them; a permutation of {@code 0} to {@code layout().channels() - 1}
     */
    default int[] codedChannelOrder() {
        var order = new int[layout().channels()];
        for (var channel = 0; channel < order.length; channel++) {
            order[channel] = channel;
        }
        return order;
    }

    /**
     * Takes the next packet, whose blocks {@link #poll()} then returns.
     *
     * <p>The packet's data must stay unchanged until its output is drained. A packet this method rejects with an
     * exception yields no block.
     *
     * @param packet the next packet in decoding order
     * @throws IllegalStateException if the output of the previous call is not drained, or {@link #finish()} ran and
     * the decoder does not document that it takes another stream
     * @throws MediaException.Malformed if the packet is corrupt
     * @throws MediaException.Unsupported if the packet uses a coding tool this decoder lacks
     * @throws MediaException.LimitExceeded if the packet needs more than the decoder's limits allow
     * @throws MediaException if the packet cannot be decoded
     * @throws InterruptedException if the thread is interrupted
     */
    void decode(Packet packet) throws MediaException, InterruptedException;

    /**
     * Decodes and returns the next block of samples that is due.
     *
     * @return the block, valid until the next call on this decoder that decodes, conceals, finishes, polls or closes,
     * or {@code null} when nothing is due until the next packet
     * @throws MediaException.Malformed if the packet is corrupt from this block on, or the stream fails the integrity
     * check that {@link AudioDecoderOptions#verifyIntegrity()} requested
     * @throws MediaException.Unsupported if the packet uses a coding tool this decoder lacks
     * @throws MediaException.LimitExceeded if the block needs more than the decoder's limits allow
     * @throws MediaException if the block cannot be decoded
     * @throws InterruptedException if the thread is interrupted
     */
    AudioBuffer poll() throws MediaException, InterruptedException;

    /**
     * Ends the stream after the last packet, which makes every block the decoder still holds due.
     *
     * @throws IllegalStateException if the output of the previous call is not drained
     * @throws MediaException.Malformed if the stream fails the integrity check that
     * {@link AudioDecoderOptions#verifyIntegrity()} requested
     * @throws MediaException if the held blocks cannot be decoded
     * @throws InterruptedException if the thread is interrupted
     */
    void finish() throws MediaException, InterruptedException;

    /**
     * Returns whether the decoder also outputs the stream's integer samples, bit for bit, through
     * {@link #pollIntegers()}.
     *
     * @implSpec The default implementation returns {@code false}.
     * @return {@code true} for codecs that code integer samples
     */
    default boolean supportsIntegerOutput() {
        return false;
    }

    /**
     * Returns the sample size of the stream's integer samples as the stream declares it before the first block.
     *
     * <p>A stream may change its sample size later; each {@link IntegerAudioBuffer} reports its own.
     *
     * @implSpec The default implementation returns 0.
     * @return the size in bits, from 1 to 32, or 0 when the decoder has no integer output or the stream declares no
     * size before its first block
     */
    default int bitsPerSample() {
        return 0;
    }

    /**
     * Decodes and returns the next block that is due as the stream's integer samples.
     *
     * <p>The blocks hold the samples of {@link #poll()}'s blocks, in the same number and order, before their scaling
     * to floats.
     *
     * @implSpec The default implementation throws {@link UnsupportedOperationException}.
     * @return the block, valid as long as {@link #poll()}'s, or {@code null} when nothing is due until the next packet
     * @throws IllegalStateException if the blocks due are concealed ones, which {@link #poll()} returns
     * @throws UnsupportedOperationException if {@link #supportsIntegerOutput()} is {@code false}
     * @throws MediaException.Malformed if the packet is corrupt from this block on, or the stream fails the integrity
     * check that {@link AudioDecoderOptions#verifyIntegrity()} requested
     * @throws MediaException.Unsupported if the packet uses a coding tool this decoder lacks
     * @throws MediaException if the block cannot be decoded
     * @throws InterruptedException if the thread is interrupted
     */
    default IntegerAudioBuffer pollIntegers() throws MediaException, InterruptedException {
        throw new UnsupportedOperationException(getClass().getSimpleName() + " has no integer output");
    }

    /**
     * Returns whether the decoder also outputs 64-bit float samples through
     * {@link #pollDoubles()}, exact for 64-bit float samples and for integer
     * samples of up to 53 bits.
     *
     * @implSpec The default implementation returns {@code false}.
     * @return {@code true} for codecs of integer or floating-point samples that keep them exactly
     */
    default boolean supportsDoubleOutput() {
        return false;
    }

    /**
     * Decodes and returns the next block that is due as 64-bit float samples.
     *
     * <p>The blocks hold the samples of {@link #poll()}'s blocks, in the same number and order, at double precision:
     * 64-bit float samples unchanged, and integer samples scaled by {@code 2^-(bitsPerSample - 1)} exactly up to
     * 53 bits.
     *
     * @implSpec The default implementation throws {@link UnsupportedOperationException}.
     * @return the block, valid as long as {@link #poll()}'s, or {@code null} when nothing is due until the next packet
     * @throws IllegalStateException if the blocks due are concealed ones, which {@link #poll()} returns
     * @throws UnsupportedOperationException if {@link #supportsDoubleOutput()} is {@code false}
     * @throws MediaException.Malformed if the packet is corrupt from this block on, or the stream fails the integrity
     * check that {@link AudioDecoderOptions#verifyIntegrity()} requested
     * @throws MediaException.Unsupported if the packet uses a coding tool this decoder lacks
     * @throws MediaException if the block cannot be decoded
     * @throws InterruptedException if the thread is interrupted
     */
    default DoubleAudioBuffer pollDoubles() throws MediaException, InterruptedException {
        throw new UnsupportedOperationException(getClass().getSimpleName() + " has no double output");
    }

    /**
     * Returns whether the decoder can stand in for lost packets through {@link #conceal(int)}.
     *
     * @implSpec The default implementation returns {@code false}.
     * @return {@code true} for decoders that synthesize a replacement for a span of lost packets
     */
    default boolean supportsConcealment() {
        return false;
    }

    /**
     * Conceals a span of lost packets, whose replacement {@link #poll()} then returns.
     *
     * <p>A receiver that never got part of the stream, for example the packets of an RTP timestamp gap, calls this
     * method in place of {@link #decode(Packet)} for that span, polls the blocks that replace it, then goes on with the
     * packets that follow it. The decoder synthesizes the span from the signal decoded before it, fades a long span to
     * silence, and leaves its state so that the next packet continues without a discontinuity; packets that refer to
     * the lost ones (prediction, a bit reservoir) decode as well as the missing data allows. Before the first packet
     * the replacement is silence.
     *
     * <p>The span is produced in whole concealment units of the codec, the nearest whole number of them and at
     * least one: the frame length for codecs of fixed frame length, 2.5 ms for Opus, half the last block for
     * Vorbis and one sample for uncompressed and lossless codecs; each decoder documents its unit. The blocks have
     * the format of the last decoded block, or {@link #sampleRate()} and {@link #layout()} before the first. The
     * output is deterministic: it depends only on the packets decoded before and on {@code samples}.
     *
     * @implSpec The default implementation throws {@link UnsupportedOperationException}.
     * @param samples the duration of the lost span in samples per channel at the output rate, positive
     * @return the number of samples per channel the blocks due hold in all
     * @throws IllegalArgumentException if {@code samples} is not positive
     * @throws IllegalStateException if the output of the previous call is not drained
     * @throws UnsupportedOperationException if {@link #supportsConcealment()} is {@code false}
     * @throws InterruptedException if the thread is interrupted
     */
    default int conceal(int samples) throws InterruptedException {
        throw new UnsupportedOperationException(getClass().getSimpleName() + " cannot conceal lost packets");
    }

    /**
     * Releases the decoder's resources.
     *
     * <p>The default implementation holds none and does nothing.
     */
    @Override
    default void close() {
    }
}
