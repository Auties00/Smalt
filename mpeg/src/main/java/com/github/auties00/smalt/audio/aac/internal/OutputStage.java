package com.github.auties00.smalt.audio.aac.internal;

import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.audio.AudioBuffer;
import com.github.auties00.smalt.audio.ChannelLayout;
import com.github.auties00.smalt.audio.aac.internal.drc.MpegDrcDecoder;
import com.github.auties00.smalt.audio.aac.internal.usac.UsacDecoder;

import java.util.Arrays;
import java.util.function.Consumer;

/**
 * Processes the decoded blocks of an AAC stream before they leave the decoder: the MPEG-D DRC (ISO/IEC 23003-4) of
 * the {@code uniDrc()} payloads that the fill elements of a block carry (ISO/IEC 14496-3 as amended for MPEG-D DRC,
 * extension type {@link #EXT_UNI_DRC}), then the downmix.
 *
 * <p>The frame decoder hands over the payloads of each block as it parses them, and the block itself right after.
 * The MPEG-D DRC decoder starts with the first block that carries a payload, and then processes every block,
 * repeating the last gains of a block without a payload. Its delay (that of its peak limiter, and of any parametric
 * DRC or equalizer it selects) is taken out of the block it starts with, which is shorter by it, and emitted by
 * {@link #flush(Consumer)}. A corrupt payload repeats the previous gains, or, before the DRC decoder started, leaves
 * the block as it is. Instances are not thread-safe.
 */
public final class OutputStage {
    /**
     * The extension type of a fill element holding a {@code uniDrc()} payload.
     */
    public static final int EXT_UNI_DRC = 4;

    private final Downmixer downmixer;

    private final UsacDecoder.DrcRequest request;

    /**
     * The {@code uniDrc()} payload of the block being decoded, its length in bits, or -1 when it carries none.
     */
    private byte[] payload = new byte[0];

    private int payloadBits = -1;

    /**
     * The MPEG-D DRC decoder, or {@code null} before the first payload.
     */
    private MpegDrcDecoder drc;

    /**
     * The format the DRC decoder was created for.
     */
    private ChannelLayout drcLayout;

    private int drcRate;

    private int drcFrames;

    /**
     * The audio the DRC decoder processes in place, one plane per channel.
     */
    private float[][] work = new float[0][];

    /**
     * The number of output samples of the DRC decoder still to discard for its delay.
     */
    private int discard;

    /**
     * The buffer the processed block is handed out in.
     */
    private AudioBuffer processed;

    /**
     * Creates a stage.
     *
     * @param downmixer the downmixer, or {@code null} to output every decoded channel
     * @param request the playback request of the MPEG-D DRC decoder
     */
    public OutputStage(Downmixer downmixer, UsacDecoder.DrcRequest request) {
        this.downmixer = downmixer;
        this.request = request;
    }

    /**
     * {@return the downmixer, or {@code null} when every decoded channel is output}
     */
    public Downmixer downmixer() {
        return downmixer;
    }

    /**
     * {@return whether the MPEG-D DRC decoder normalizes the loudness of the program to a target}
     */
    public boolean normalizes() {
        return !Float.isNaN(request.targetLoudness());
    }

    /**
     * Keeps the {@code uniDrc()} payload of a fill element of the block being decoded; a later one of the same block
     * replaces it.
     *
     * @param reader the bit source, after the extension type
     * @param bits the number of payload bits
     */
    public void readUniDrc(AacBitReader reader, long bits) {
        var count = (int) Math.max(0, Math.min(bits, reader.bitsLeft()));
        var bytes = (count + 7) >> 3;
        if (payload.length < bytes) {
            payload = new byte[bytes];
        }
        Arrays.fill(payload, 0, bytes, (byte) 0);
        var whole = count >> 3;
        for (var i = 0; i < whole; i++) {
            payload[i] = (byte) reader.read(8);
        }
        var rest = count & 7;
        if (rest != 0) {
            payload[whole] = (byte) (reader.read(rest) << (8 - rest));
        }
        payloadBits = count;
    }

    /**
     * {@return the layout the stage outputs for a decoded layout}
     *
     * @param decoded the layout of the decoded blocks
     */
    public ChannelLayout layout(ChannelLayout decoded) {
        return downmixer == null ? decoded : downmixer.layout(decoded);
    }

    /**
     * Returns a consumer that processes each block before handing it to another.
     *
     * @param sink receives the processed blocks, valid only during the call
     * @return the consumer
     */
    public Consumer<AudioBuffer> wrap(Consumer<AudioBuffer> sink) {
        return block -> process(block, sink);
    }

    /**
     * Processes a decoded block and hands the result, unless the DRC delay swallows all of it, to a sink.
     *
     * @param block the decoded block, after its payloads were read
     * @param sink receives the processed block, valid only during the call
     * @throws MediaException.Malformed if the {@code uniDrc()} payload is invalid
     */
    public void process(AudioBuffer block, Consumer<AudioBuffer> sink) {
        var bits = payloadBits;
        payloadBits = -1;
        var current = block;
        if (bits >= 0 || drc != null) {
            current = applyDrc(block, bits);
            if (current == null) {
                return;
            }
        }
        sink.accept(downmixer == null ? current : downmixer.process(current));
    }

    /**
     * Runs the MPEG-D DRC decoder over a block.
     *
     * @param block the decoded block
     * @param bits the number of bits of the block's payload, or -1 when it carries none
     * @return the processed samples, or {@code null} when the delay swallows all of them
     */
    private AudioBuffer applyDrc(AudioBuffer block, int bits) {
        var frames = block.frames();
        var layout = block.layout();
        if (drc == null || !layout.equals(drcLayout) || block.sampleRate() != drcRate || frames != drcFrames) {
            if (bits < 0) {
                drc = null;
                return block;
            }
            drc = MpegDrcDecoder.aacInBand(block.sampleRate(), layout.channels(), frames, request.targetLoudness(),
                    request.effectRequest(), request.boost(), request.compress());
            drcLayout = layout;
            drcRate = block.sampleRate();
            drcFrames = frames;
            work = new float[layout.channels()][frames];
            processed = new AudioBuffer(layout, block.sampleRate(), frames);
            discard = -1;
        }
        for (var channel = 0; channel < work.length; channel++) {
            System.arraycopy(block.plane(channel), 0, work[channel], 0, frames);
        }
        try {
            drc.processInBand(work, bits < 0 ? null : payload, Math.max(bits, 0));
        } catch (MediaException.Malformed failure) {
            if (discard < 0) {
                // a first payload the decoder cannot use starts nothing: the next payload tries again
                drc = null;
                return block;
            }
            // a corrupt payload repeats the previous gains
            for (var channel = 0; channel < work.length; channel++) {
                System.arraycopy(block.plane(channel), 0, work[channel], 0, frames);
            }
            try {
                drc.processInBand(work, null, 0);
            } catch (MediaException.Malformed again) {
                drc = null;
                return block;
            }
        }
        if (discard < 0) {
            discard = drc.delay();
        }
        var skip = Math.min(discard, frames);
        discard -= skip;
        return emit(skip, frames - skip);
    }

    /**
     * Copies samples of the DRC output into the buffer handed out.
     *
     * @param start the first sample
     * @param count the number of samples
     * @return the buffer, or {@code null} when {@code count} is 0
     */
    private AudioBuffer emit(int start, int count) {
        if (count <= 0) {
            return null;
        }
        for (var channel = 0; channel < work.length; channel++) {
            System.arraycopy(work[channel], start, processed.plane(channel), 0, count);
        }
        processed.setFrames(count);
        return processed;
    }

    /**
     * Emits the samples the MPEG-D DRC decoder still delays, processed over silence.
     *
     * @param sink receives the samples, valid only during the call
     */
    public void flush(Consumer<AudioBuffer> sink) {
        if (drc == null) {
            return;
        }
        var remaining = drc.delay();
        while (remaining > 0) {
            for (var plane : work) {
                Arrays.fill(plane, 0);
            }
            drc.processInBand(work, null, 0);
            var count = Math.min(remaining, drcFrames);
            var block = emit(0, count);
            sink.accept(downmixer == null ? block : downmixer.process(block));
            remaining -= count;
        }
        drc = null;
    }
}
