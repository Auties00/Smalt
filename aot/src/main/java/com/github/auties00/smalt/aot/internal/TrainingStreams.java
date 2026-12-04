package com.github.auties00.smalt.aot.internal;

import com.github.auties00.smalt.track.Codec;
import com.github.auties00.smalt.track.Packet;
import com.github.auties00.smalt.track.Track;

import java.io.IOException;
import java.util.List;

/**
 * Reads the coded training streams this module bundles, for the decoders of codecs Smalt does not encode, or
 * whose coding tools its encoder does not use.
 */
final class TrainingStreams {
    /**
     * The first track of a training stream and its packets.
     *
     * @param track the first track of the stream
     * @param packets the packets of the track, in decoding order
     */
    record Demuxed(Track track, List<Packet> packets) {
    }

    /**
     * Prevents instantiation.
     */
    private TrainingStreams() {
        throw new AssertionError();
    }

    /**
     * Returns the bytes of a training stream.
     *
     * @param path the resource path, relative to this package
     * @return the bytes
     * @throws IllegalStateException if the resource is missing
     */
    static byte[] bytes(String path) {
        try (var input = TrainingStreams.class.getResourceAsStream(path)) {
            if (input == null) {
                throw new IllegalStateException("missing training stream " + path);
            }
            return input.readAllBytes();
        } catch (IOException exception) {
            throw new IllegalStateException("unreadable training stream " + path, exception);
        }
    }

    /**
     * Reads an H.264 training stream, an Annex B byte stream, as one packet that the decoder splits into its access
     * units, behind a track without a decoder configuration record.
     *
     * @param path the resource path, relative to this package
     * @return the track and its packet
     * @throws IllegalStateException if the resource is missing
     */
    static Demuxed h264(String path) {
        var packet = new Packet(1, bytes(path), Packet.NO_TIMESTAMP, Packet.NO_TIMESTAMP, 0, true);
        return new Demuxed(VideoStreams.track(Codec.H264, null), List.of(packet));
    }
}
