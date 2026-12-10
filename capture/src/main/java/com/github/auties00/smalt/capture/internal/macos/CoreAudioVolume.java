package com.github.auties00.smalt.capture.internal.macos;

import com.github.auties00.smalt.capture.audio.AudioDevice;
import com.github.auties00.smalt.exception.MediaException;

import java.io.IOException;
import java.lang.foreign.Arena;

import static java.lang.foreign.ValueLayout.JAVA_FLOAT;

/**
 * Reads and sets the volume and mute of a CoreAudio device.
 *
 * <p>The volume is the virtual main volume of the audio hardware service
 * ({@code kAudioHardwareServiceDeviceProperty_VirtualMainVolume}), the scalar the menu bar's volume
 * control shows and sets: the main element's volume where the device has one, or else the mean of its
 * channels' volumes, which setting it scales together so their balance is kept. The mute is the main
 * element's {@code kAudioDevicePropertyMute}. Both are read in the scope of the device's direction. A
 * device whose driver exposes no such control has none, as do aggregate devices of this process.
 */
final class CoreAudioVolume {
    /**
     * {@code kAudioHardwareUnknownPropertyError}.
     */
    private static final int UNKNOWN_PROPERTY = FourCc.of("who?");

    /**
     * {@code kAudioHardwareIllegalOperationError}.
     */
    private static final int ILLEGAL_OPERATION = FourCc.of("nope");

    /**
     * {@code kAudioHardwareUnsupportedOperationError}.
     */
    private static final int UNSUPPORTED_OPERATION = FourCc.of("unop");

    private CoreAudioVolume() {
        throw new AssertionError();
    }

    /**
     * Reads the virtual main volume.
     *
     * @param device the device to read
     * @return the level from {@code 0} to {@code 1}
     * @throws MediaException.Io if the device is gone or the read fails
     * @throws MediaException.Unsupported if the device has no volume control
     */
    static float volume(AudioDevice device) {
        var object = resolve(device);
        var scope = scope(device);
        if (!CoreAudio.hasServiceProperty(object, CoreAudio.VIRTUAL_MAIN_VOLUME, scope)) {
            throw unsupported(device, "volume");
        }
        try (var arena = Arena.ofConfined()) {
            var value = arena.allocate(JAVA_FLOAT);
            check(device, "volume", CoreAudio.serviceFloat(object, CoreAudio.VIRTUAL_MAIN_VOLUME, scope, value),
                    "AudioHardwareServiceGetPropertyData(VirtualMainVolume)");
            return value.get(JAVA_FLOAT, 0);
        }
    }

    /**
     * Sets the virtual main volume.
     *
     * @param device the device to change
     * @param volume the level from {@code 0} to {@code 1}
     * @throws MediaException.Io if the device is gone or the write fails
     * @throws MediaException.Unsupported if the device has no settable volume control
     */
    static void setVolume(AudioDevice device, float volume) {
        var object = resolve(device);
        var scope = scope(device);
        if (!CoreAudio.hasServiceProperty(object, CoreAudio.VIRTUAL_MAIN_VOLUME, scope)) {
            throw unsupported(device, "volume");
        }
        check(device, "volume", CoreAudio.setServiceFloat(object, CoreAudio.VIRTUAL_MAIN_VOLUME, scope, volume),
                "AudioHardwareServiceSetPropertyData(VirtualMainVolume)");
    }

    /**
     * Reads the main element's mute.
     *
     * @param device the device to read
     * @return whether it is muted
     * @throws MediaException.Io if the device is gone
     * @throws MediaException.Unsupported if the device has no mute control
     */
    static boolean muted(AudioDevice device) {
        var object = resolve(device);
        var value = CoreAudio.intProperty(object, CoreAudio.MUTE, scope(device), -1);
        if (value == -1) {
            throw unsupported(device, "mute");
        }
        return value != 0;
    }

    /**
     * Sets the main element's mute.
     *
     * @param device the device to change
     * @param muted whether it is muted
     * @throws MediaException.Io if the device is gone or the write fails
     * @throws MediaException.Unsupported if the device has no settable mute control
     */
    static void setMuted(AudioDevice device, boolean muted) {
        var object = resolve(device);
        check(device, "mute", CoreAudio.setIntProperty(object, CoreAudio.MUTE, scope(device), muted ? 1 : 0),
                "AudioObjectSetPropertyData(Mute)");
    }

    /**
     * Resolves a device to its current audio object.
     *
     * @param device the device to look up
     * @return the {@code AudioObjectID}
     * @throws MediaException.Io if no device has its UID any more
     */
    private static int resolve(AudioDevice device) {
        var object = CoreAudioDevices.resolve(device.id());
        if (object == 0) {
            var message = "the audio device " + device.name() + " is gone: it was unplugged or removed";
            throw new MediaException.Io(message, new IOException(message));
        }
        return object;
    }

    /**
     * Returns the property scope of a device's direction.
     *
     * @param device the device whose direction decides
     * @return {@link CoreAudio#SCOPE_INPUT} or {@link CoreAudio#SCOPE_OUTPUT}
     */
    private static int scope(AudioDevice device) {
        return device.direction() == AudioDevice.Direction.INPUT ? CoreAudio.SCOPE_INPUT : CoreAudio.SCOPE_OUTPUT;
    }

    /**
     * Throws when a request failed.
     *
     * @param device the device the request was for
     * @param control {@code volume} or {@code mute}
     * @param status the {@code OSStatus}
     * @param operation the failed call
     * @throws MediaException.Unsupported if the device has no such settable control
     * @throws MediaException.Io if the call failed otherwise
     */
    private static void check(AudioDevice device, String control, int status, String operation) {
        if (status == UNKNOWN_PROPERTY || status == ILLEGAL_OPERATION || status == UNSUPPORTED_OPERATION) {
            throw unsupported(device, control);
        }
        CoreAudio.check(status, operation);
    }

    /**
     * Builds the refusal of a device without a control.
     *
     * @param device the device that lacks the control
     * @param control {@code volume} or {@code mute}
     * @return the exception
     */
    private static MediaException.Unsupported unsupported(AudioDevice device, String control) {
        return new MediaException.Unsupported.Feature("audio device " + control, "the audio device " + device.name()
                + " has no " + control + " control that applications can use");
    }
}
