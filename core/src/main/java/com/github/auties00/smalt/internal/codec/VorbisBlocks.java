package com.github.auties00.smalt.internal.codec;

import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.internal.header.XiphLacing;

/**
 * Tells the block sizes of Vorbis packets, which give their durations: a packet lasts a quarter of its block and of the
 * block before it (Vorbis I section 4.3.8), the first one of a stream half its own.
 *
 * <p>Instances are immutable and thread-safe.
 */
public final class VorbisBlocks {
    private final int[] blocks;

    private final int modeBits;

    private VorbisBlocks(int[] blocks) {
        this.blocks = blocks;
        this.modeBits = VorbisSetup.ilog(blocks.length - 1);
    }

    /**
     * Reads the block sizes of a stream.
     *
     * @param config the three Vorbis headers in Xiph lacing, or {@code null}
     * @return the sizes, or {@code null} when the headers do not tell them
     */
    public static VorbisBlocks of(byte[] config) {
        try {
            var headers = config == null ? null : XiphLacing.unlace(config);
            if (headers == null || headers.length != 3 || headers[0].length < 30 || headers[0][0] != 1) {
                return null;
            }
            var sizes = headers[0][28] & 0xFF;
            var modes = VorbisSetup.modeBlockFlags(headers[2], headers[0][11] & 0xFF);
            var blocks = new int[modes.length];
            for (var mode = 0; mode < blocks.length; mode++) {
                blocks[mode] = 1 << (modes[mode] ? sizes >> 4 : sizes & 0x0F);
            }
            return new VorbisBlocks(blocks);
        } catch (MediaException.Malformed exception) {
            // the decoder reports the damage
            return null;
        }
    }

    /**
     * {@return the block size of a packet in samples, or 0 for a packet that is no audio}
     *
     * @param packet the packet to look at
     */
    public int block(byte[] packet) {
        if (packet.length == 0 || (packet[0] & 1) != 0) {
            return 0;
        }
        // at most 64 modes, so the mode number always fits in the 7 bits after the packet type bit
        var mode = ((packet[0] & 0xFF) >> 1) & ((1 << modeBits) - 1);
        return mode < blocks.length ? blocks[mode] : 0;
    }

    /**
     * {@return the samples a packet lasts}
     *
     * @param previous the block size of the packet before it, or 0 for the first of the stream
     * @param block the block size of the packet
     */
    public static int duration(int previous, int block) {
        return previous == 0 ? block / 2 : previous / 4 + block / 4;
    }
}
