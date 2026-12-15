package com.github.auties00.smalt.container.internal;

import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.track.Packet;

import java.util.Arrays;

/**
 * Reads the codec configuration changes that packets signal through
 * {@link com.github.auties00.smalt.track.PacketSideData#newCodecConfig()}.
 */
public final class ConfigChanges {
    /**
     * Prevents instantiation.
     */
    private ConfigChanges() {
        throw new AssertionError();
    }

    /**
     * Returns the codec configuration a packet establishes when it differs from the one in use.
     *
     * @param packet the packet whose side data may carry a new configuration
     * @param current the configuration in use, or {@code null} when there is none
     * @return the new configuration, or {@code null} when the packet keeps {@code current}
     * @throws MediaException.Unsupported.Feature if the packet switches its track to another codec
     * ({@link com.github.auties00.smalt.track.PacketSideData#newTrack()}), which a consumer of one configuration
     * cannot follow
     */
    public static byte[] changed(Packet packet, byte[] current) throws MediaException.Unsupported.Feature {
        rejectSwitch(packet);
        var next = packet.sideData().newCodecConfig().orElse(null);
        return next == null || Arrays.equals(next, current) ? null : next;
    }

    /**
     * Returns the codec configuration a packet establishes when it differs from the one in use, for a packet that
     * {@link #changed(Packet, byte[])} accepted earlier and that therefore switches its track to no other codec.
     *
     * @param packet the accepted packet
     * @param current the configuration in use, or {@code null} when there is none
     * @return the new configuration, or {@code null} when the packet keeps {@code current}
     */
    public static byte[] acceptedChange(Packet packet, byte[] current) {
        var next = packet.sideData().newCodecConfig().orElse(null);
        return next == null || Arrays.equals(next, current) ? null : next;
    }

    /**
     * Rejects a packet that switches its track to another codec or other sound parameters, as an MP4 track whose
     * sample descriptions differ in their codec does.
     *
     * @param packet the packet about to be consumed
     * @throws MediaException.Unsupported.Feature if the packet carries a new track description
     */
    public static void rejectSwitch(Packet packet) throws MediaException.Unsupported.Feature {
        var track = packet.sideData().newTrack().orElse(null);
        if (track != null) {
            throw new MediaException.Unsupported.Feature("codec switch", "track " + packet.trackId() + " switches to "
                    + track.codec().displayName() + " in mid-stream, which this consumer cannot follow; split the "
                    + "stream where it switches or transcode the track");
        }
    }

    /**
     * Rejects a packet that changes the codec configuration of a container that stores one
     * configuration per track.
     *
     * @param packet the packet about to be written
     * @param current the configuration in use, or {@code null} when there is none
     * @param container the name of the container, for the message
     * @throws MediaException.Unsupported if the packet changes the configuration
     */
    public static void reject(Packet packet, byte[] current, String container) throws MediaException.Unsupported {
        if (changed(packet, current) != null) {
            throw unsupported(container, packet.trackId());
        }
    }

    /**
     * Returns the failure of a container that cannot store a codec configuration change.
     *
     * @param container the name of the container
     * @param trackId the identifier of the track that changes
     * @return the exception to throw
     */
    public static MediaException.Unsupported unsupported(String container, int trackId) {
        return new MediaException.Unsupported.Feature(container + " codec configuration change",
                "track " + trackId + " changes its codec configuration, which " + container
                        + " cannot store; transcode the track or split the output where it changes");
    }
}
