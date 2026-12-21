package com.github.auties00.smalt.audio.aac.internal;

import com.github.auties00.smalt.audio.AudioBuffer;
import com.github.auties00.smalt.audio.ChannelLayout;
import com.github.auties00.smalt.audio.aac.internal.drc.MpegDrcDecoder;
import com.github.auties00.smalt.audio.aac.internal.usac.UsacDecoder;
import com.github.auties00.smalt.exception.MediaException;

import java.util.Arrays;

/**
 * Processes the decoded blocks of an AAC stream before they leave the decoder: the MPEG-D DRC (ISO/IEC 23003-4) of
 * the {@code uniDrc()} payloads that the fill elements of a block carry (ISO/IEC 14496-3 as amended for MPEG-D DRC,
 * extension type {@link #EXT_UNI_DRC}), then the downmix.
 *
 * <p>The frame decoder hands over the payloads of each block as it parses them, and the block itself right after.
 * The MPEG-D DRC decoder starts with the first block that carries a payload, and then processes every block,
 * repeating the last gains of a block without a payload. Its delay (that of its peak limiter, and of any parametric
 * DRC or equalizer it selects) is taken out of the block it starts with, which is shorter by it, and returned
 * by {@link #drain()} after {@link #finish()}. A corrupt payload repeats the previous gains, or, before the DRC
 * decoder started, leaves the block as it is. Instances are not thread-safe.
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
     * The number of delayed samples {@link #drain()} still returns.
     */
    private int draining;

    /**
     * The buffer of the processed block.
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
     * {@return whether the MPEG-D DRC decoder runs, whose gains carry from one block to the next}
     */
    public boolean drcActive() {
        return drc != null;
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
     * {@return the number of samples the MPEG-D DRC decoder will still take out of the next blocks for its delay}
     */
    public int swallowed() {
        return drc == null ? 0 : Math.max(discard, 0);
    }

    /**
     * Processes a decoded block.
     *
     * @param block the decoded block, after its payloads were read
     * @return the processed block, valid until the next call, or {@code null} when the DRC delay swallows all of it
     * @throws MediaException.Malformed if the {@code uniDrc()} payload is invalid
     */
    public AudioBuffer process(AudioBuffer block) throws MediaException.Malformed {
        var bits = payloadBits;
        payloadBits = -1;
        var current = block;
        if (bits >= 0 || drc != null) {
            current = applyDrc(block, bits);
            if (current == null) {
                return null;
            }
        }
        return downmixer == null ? current : downmixer.process(current);
    }

    /**
     * Runs the MPEG-D DRC decoder over a block.
     *
     * @param block the decoded block
     * @param bits the number of bits of the block's payload, or -1 when it carries none
     * @return the processed samples, or {@code null} when the delay swallows all of them
     */
    private AudioBuffer applyDrc(AudioBuffer block, int bits) throws MediaException.Malformed {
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
        return output(skip, frames - skip);
    }

    /**
     * Copies samples of the DRC output into {@link #processed}.
     *
     * @param start the first sample
     * @param count the number of samples
     * @return the buffer, or {@code null} when {@code count} is 0
     */
    private AudioBuffer output(int start, int count) {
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
     * Ends the stream, which makes the samples the MPEG-D DRC decoder still delays due from {@link #drain()}; the next
     * payload starts the DRC decoder over.
     */
    public void finish() {
        draining = drc == null ? 0 : drc.delay();
        if (draining == 0) {
            drc = null;
        }
    }

    /**
     * Returns the next samples the MPEG-D DRC decoder still delays, processed over silence.
     *
     * @return the samples, valid until the next call, or {@code null} when none is left
     */
    public AudioBuffer drain() throws MediaException.Malformed {
        if (draining == 0) {
            return null;
        }
        for (var plane : work) {
            Arrays.fill(plane, 0);
        }
        drc.processInBand(work, null, 0);
        var count = Math.min(draining, drcFrames);
        draining -= count;
        if (draining == 0) {
            drc = null;
        }
        var block = output(0, count);
        return downmixer == null ? block : downmixer.process(block);
    }
}
