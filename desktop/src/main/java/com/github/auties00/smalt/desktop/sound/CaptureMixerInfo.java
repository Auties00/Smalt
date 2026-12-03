package com.github.auties00.smalt.desktop.sound;

import javax.sound.sampled.Mixer;

/**
 * Describes the mixer of one capture device of {@code smalt-capture}: an input device, or the loopback of an output
 * device.
 *
 * <p>The class names no type of {@code smalt-capture}, so {@link SmaltMixerProvider} can test an info against it
 * when that artifact is absent. Java Sound compares infos by identity; {@link CaptureMixers} keeps one per device.
 */
final class CaptureMixerInfo extends Mixer.Info {
    /**
     * The vendor every Smalt mixer reports.
     */
    static final String VENDOR = "Smalt";

    /**
     * The operating system's identifier of the device.
     */
    private final String id;

    /**
     * Whether the mixer captures the mix an output device plays.
     */
    private final boolean loopback;

    /**
     * Constructs the info.
     *
     * @param id the operating system's identifier of the device
     * @param name the device's label
     * @param loopback whether the mixer captures the mix an output device plays
     * @param version the version of the provider
     */
    CaptureMixerInfo(String id, String name, boolean loopback, String version) {
        super(loopback ? name + " (loopback)" : name, VENDOR, loopback
                ? "Capture of the mix the output device plays, through smalt-capture"
                : "Capture of the input device, through smalt-capture", version);
        this.id = id;
        this.loopback = loopback;
    }

    /**
     * {@return the operating system's identifier of the device}
     */
    String id() {
        return id;
    }

    /**
     * {@return whether the mixer captures the mix an output device plays}
     */
    boolean loopback() {
        return loopback;
    }
}
