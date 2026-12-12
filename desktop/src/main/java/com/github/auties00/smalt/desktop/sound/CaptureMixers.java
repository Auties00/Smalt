package com.github.auties00.smalt.desktop.sound;

import com.github.auties00.smalt.capture.audio.AudioDevice;
import com.github.auties00.smalt.capture.audio.AudioDevices;
import com.github.auties00.smalt.capture.exception.CaptureException;

import javax.sound.sampled.Mixer;
import java.util.ArrayList;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;

/**
 * Keeps the mixer of every capture device {@code smalt-capture} has listed, so that a device keeps one info and one
 * mixer across listings.
 *
 * <p>Only {@link SmaltMixerProvider} calls this class, after checking that {@code smalt-capture} is present.
 */
final class CaptureMixers {
    /**
     * The mixers, by direction and device identifier.
     */
    private static final ConcurrentMap<String, CaptureMixer> MIXERS = new ConcurrentHashMap<>();

    /**
     * The version the mixers report.
     */
    private static final String VERSION = version();

    /**
     * Prevents instantiation.
     */
    private CaptureMixers() {
        throw new AssertionError();
    }

    /**
     * Lists the devices and returns the infos of their mixers.
     *
     * @return the infos of the input devices, then of the loopbacks of the output devices, each list in the order
     * {@code smalt-capture} lists the devices; the devices listed before an enumeration failure
     */
    static Mixer.Info[] infos() {
        var result = new ArrayList<Mixer.Info>();
        try {
            for (var input : AudioDevices.inputs()) {
                result.add(mixer(input, false).getMixerInfo());
            }
            for (var output : AudioDevices.outputs()) {
                result.add(mixer(output, true).getMixerInfo());
            }
        } catch (CaptureException exception) {
            // a failing enumeration leaves the devices listed so far, as a platform without devices lists none
        }
        return result.toArray(Mixer.Info[]::new);
    }

    /**
     * Returns the mixer of an info this class returned.
     *
     * @param info an info of {@link #infos()}
     * @return the mixer
     * @throws IllegalArgumentException if the info was not listed by this class
     */
    static CaptureMixer mixer(CaptureMixerInfo info) {
        var mixer = MIXERS.get(key(info.id(), info.loopback()));
        if (mixer == null || mixer.getMixerInfo() != info) {
            throw new IllegalArgumentException("not a listed Smalt mixer: " + info);
        }
        return mixer;
    }

    /**
     * Finds a device as it is listed now.
     *
     * @param info the info of the device's mixer
     * @return the device, or empty when it is no longer listed
     * @throws CaptureException if the platform's device enumeration fails
     */
    static Optional<? extends AudioDevice> device(CaptureMixerInfo info) throws CaptureException {
        return info.loopback() ? AudioDevices.output(info.id()) : AudioDevices.input(info.id());
    }

    /**
     * Returns the mixer of a listed device, creating it on its first listing and recording the device's latest
     * formats.
     *
     * @param device the listed device
     * @param loopback whether the mixer captures the mix the device plays
     * @return the mixer
     */
    private static CaptureMixer mixer(AudioDevice device, boolean loopback) {
        var mixer = MIXERS.computeIfAbsent(key(device.id(), loopback),
                _ -> new CaptureMixer(new CaptureMixerInfo(device.id(), device.name(), loopback, VERSION), device));
        mixer.update(device);
        return mixer;
    }

    /**
     * Returns the key of a device's mixer.
     *
     * @param id the device's identifier
     * @param loopback whether the mixer captures the mix the device plays
     * @return the key
     */
    private static String key(String id, boolean loopback) {
        return (loopback ? "output:" : "input:") + id;
    }

    /**
     * Returns the version the mixers report.
     *
     * @return the {@code Implementation-Version} of the jar manifest, or {@code "unknown"} when the classes do not
     * come from a jar that declares one
     */
    private static String version() {
        var version = CaptureMixers.class.getPackage().getImplementationVersion();
        return version != null ? version : "unknown";
    }
}
