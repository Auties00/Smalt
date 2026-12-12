package com.github.auties00.smalt.internal.codec;

import com.github.auties00.smalt.MediaLimits;
import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.metadata.XmpPacket;

/**
 * Parses XMP packets for Smalt's own readers and writers with the exceptions a parse can raise.
 *
 * <p>{@link XmpPacket#parse(byte[], MediaLimits)} declares the {@link MediaException} family, as every public parse
 * does, while it fails only as {@link MediaException.Malformed} or {@link MediaException.LimitExceeded}; this class
 * gives Smalt's internal callers that exact clause, so a writer that merges a packet from its options does not
 * appear to fail for reasons a parse cannot have.
 *
 * <p>This class is internal to Smalt and is not part of the public API.
 */
public final class XmpPackets {
    /**
     * Prevents instantiation.
     */
    private XmpPackets() {
        throw new AssertionError();
    }

    /**
     * Parses a serialized packet under the default limits.
     *
     * @param xml the serialized packet
     * @return the packet
     * @throws MediaException.Malformed if the bytes are not a well-formed packet
     * @throws MediaException.LimitExceeded if the packet exceeds the default limits
     */
    public static XmpPacket parse(byte[] xml) throws MediaException.Malformed, MediaException.LimitExceeded {
        return parse(xml, MediaLimits.DEFAULT);
    }

    /**
     * Parses a serialized packet under limits.
     *
     * @param xml the serialized packet
     * @param limits the bounds of the packet
     * @return the packet
     * @throws MediaException.Malformed if the bytes are not a well-formed packet
     * @throws MediaException.LimitExceeded if the packet exceeds the limits
     */
    public static XmpPacket parse(byte[] xml, MediaLimits limits) throws MediaException.Malformed,
            MediaException.LimitExceeded {
        try {
            return XmpPacket.parse(xml, limits);
        } catch (MediaException.Malformed | MediaException.LimitExceeded exception) {
            throw exception;
        } catch (MediaException exception) {
            throw new AssertionError("an XMP parse fails only as malformed or over a limit", exception);
        }
    }

    /**
     * Parses the text of a serialized packet under limits.
     *
     * @param xml the serialized packet
     * @param limits the bounds of the packet
     * @return the packet
     * @throws MediaException.Malformed if the text is not a well-formed packet
     * @throws MediaException.LimitExceeded if the packet exceeds the limits
     */
    public static XmpPacket parse(String xml, MediaLimits limits) throws MediaException.Malformed,
            MediaException.LimitExceeded {
        try {
            return XmpPacket.parse(xml, limits);
        } catch (MediaException.Malformed | MediaException.LimitExceeded exception) {
            throw exception;
        } catch (MediaException exception) {
            throw new AssertionError("an XMP parse fails only as malformed or over a limit", exception);
        }
    }
}
