package com.github.auties00.smalt.container.mp4;

import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.internal.heif.BoxCursor;

/**
 * Describes the bit rate of the samples of one sample description, as its bit rate box ({@code btrt},
 * ISO/IEC 14496-12 clause 8.5.2.2) declares it. {@link Mp4Demuxer#bitRate(int)} reads it, and {@link Mp4Muxer}
 * writes one, measured on the samples it stores, in the sample entry of every audio and video track of an
 * ISO base media file.
 *
 * <p>Instances are immutable and thread-safe.
 *
 * @param bufferSize the size of the decoding buffer of the elementary stream in bytes; non-negative
 * @param maxBitrate the largest rate in bits per second over any window of one second; non-negative
 * @param averageBitrate the average rate in bits per second over the whole presentation; non-negative
 */
public record BitRate(long bufferSize, long maxBitrate, long averageBitrate) {
    /**
     * Validates the rates.
     *
     * @throws IllegalArgumentException if a value is negative or does not fit an unsigned 32-bit field
     */
    public BitRate {
        if (bufferSize < 0 || bufferSize > 0xFFFFFFFFL || maxBitrate < 0 || maxBitrate > 0xFFFFFFFFL
                || averageBitrate < 0 || averageBitrate > 0xFFFFFFFFL) {
            throw new IllegalArgumentException("invalid bit rate " + bufferSize + "/" + maxBitrate + "/"
                    + averageBitrate);
        }
    }

    /**
     * Parses the payload of a {@code btrt} box.
     *
     * @param body the payload
     * @return the bit rate, or {@code null} for a truncated box
     */
    static BitRate parse(BoxCursor body) throws MediaException.Malformed {
        if (body.remaining() < 12) {
            return null;
        }
        return new BitRate(body.u32(), body.u32(), body.u32());
    }

    /**
     * Writes this bit rate as a {@code btrt} box.
     *
     * @param writer the box writer
     */
    void write(BoxWriter writer) {
        writer.begin(BoxTypes.BTRT);
        writer.u32(bufferSize);
        writer.u32(maxBitrate);
        writer.u32(averageBitrate);
        writer.end();
    }
}
