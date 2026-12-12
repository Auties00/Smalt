package com.github.auties00.smalt.capture.internal.audio;

import com.github.auties00.smalt.capture.audio.AudioDevice;
import com.github.auties00.smalt.capture.exception.CaptureException;

import java.util.List;

/**
 * Describes the device of a process loopback session: an output named after what it records, which is
 * not an endpoint of the system and has no listed format, since a process loopback mixes the sound the
 * processes play on every output.
 */
public final class ProcessLoopbackDevice {
    /**
     * The prefix of the identifiers of these devices.
     */
    private static final String PREFIX = "process-loopback:";

    private ProcessLoopbackDevice() {
        throw new AssertionError();
    }

    /**
     * Describes the device of a process loopback.
     *
     * @param processId the target process
     * @param includeTree whether the loopback records the target's tree, or every process but that tree
     * @return the device, identified as {@code process-loopback:include:<pid>} or
     * {@code process-loopback:exclude:<pid>}
     */
    public static AudioDevice.Output of(long processId, boolean includeTree) {
        return new AudioDevice.Output(PREFIX + (includeTree ? "include:" : "exclude:") + processId,
                (includeTree ? "the sound of process " : "the sound of every process but ") + processId, false, List.of());
    }

    /**
     * Fails for the device of a process loopback, which has no volume or mute control.
     *
     * @param device the audio device to check
     * @throws CaptureException.Unsupported if it is the device of a process loopback
     */
    public static void requireEndpoint(AudioDevice device) throws CaptureException.Unsupported {
        if (device.id().startsWith(PREFIX)) {
            throw new CaptureException.Unsupported("audio device volume", "the device of a process loopback ("
                    + device.name() + ") is not an endpoint and has no volume or mute control");
        }
    }
}
