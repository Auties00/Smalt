package com.github.auties00.smalt.desktop.sound;

import javax.sound.sampled.AudioSystem;
import javax.sound.sampled.Mixer;
import javax.sound.sampled.TargetDataLine;
import javax.sound.sampled.spi.MixerProvider;
import java.util.Objects;

/**
 * Provides Java Sound mixers for the microphones and the loopbacks of the speakers that {@code smalt-capture}
 * reaches, so a {@link TargetDataLine} records through WASAPI, CoreAudio, ALSA or a PulseAudio or PipeWire sound
 * server.
 *
 * <p>With {@code smalt-capture} present, every input device of
 * {@link com.github.auties00.smalt.capture.audio.AudioDevices#inputs()} has a mixer named after the device, and every
 * output device of {@link com.github.auties00.smalt.capture.audio.AudioDevices#outputs()} a mixer named after the
 * device followed by {@code " (loopback)"}, which records the mix the device plays (on Windows, on macOS 14.2 and
 * later and on Linux with a sound server; elsewhere opening its line throws
 * {@link javax.sound.sampled.LineUnavailableException}). Their vendor is {@code "Smalt"}, the system's default
 * devices come first, and each mixer has no source lines and one kind of target line, a {@link TargetDataLine} that
 * records at any whole sample rate from 1 kHz to 768 kHz and any channel count from 1 to 32 (the operating system or
 * the session converts from the device's format) in any of the encodings of {@link SampledAudio}: signed integers of
 * 8, 16, 24 or 32 bits in either byte order, unsigned 8-bit integers, 32 or 64-bit floats in either byte order, and
 * mu-law or A-law. Its default format is 16-bit signed little-endian PCM at the device's own rate and channel
 * count. Without {@code smalt-capture}, or on a platform without an audio backend, the provider has no mixers.
 *
 * <p>The JDK's own mixers stay the defaults of {@link AudioSystem#getTargetDataLine(javax.sound.sampled.AudioFormat)}
 * when they come first; a line of a Smalt mixer is reached through {@link AudioSystem#getMixer(Mixer.Info)} with an
 * info of {@link AudioSystem#getMixerInfo()} whose vendor is {@code "Smalt"}, or made the default with the system
 * property {@code javax.sound.sampled.TargetDataLine} set to
 * {@code com.github.auties00.smalt.desktop.sound.SmaltMixerProvider#<mixer name>}. Listing the mixers lists the
 * devices, which on Windows and Linux opens each one to probe its formats. On the module path, {@code smalt-capture}
 * must be resolved (required by the application or added with {@code --add-modules}) and needs
 * {@code --enable-native-access=com.github.auties00.smalt.capture}.
 *
 * <p>This class is thread-safe.
 */
public final class SmaltMixerProvider extends MixerProvider {
    /**
     * Whether {@code smalt-capture} is present.
     */
    private static final boolean CAPTURE = isCapturePresent();

    /**
     * Constructs the provider.
     */
    public SmaltMixerProvider() {
    }

    /**
     * {@inheritDoc}
     *
     * @return the infos of the input devices and of the loopbacks of the output devices, the system's default devices
     * first, or none without {@code smalt-capture}; an info stays the same object for as long as its device is
     * listed
     */
    @Override
    public Mixer.Info[] getMixerInfo() {
        return CAPTURE ? CaptureMixers.infos() : new Mixer.Info[0];
    }

    @Override
    public boolean isMixerSupported(Mixer.Info info) {
        return info instanceof CaptureMixerInfo;
    }

    /**
     * {@inheritDoc}
     *
     * @param info an info of {@link #getMixerInfo()}, or {@code null} for the mixer of the system's default input
     * device
     * @return the mixer, the same object for every call with the same info
     * @throws IllegalArgumentException if {@code info} is not an info of this provider, or is {@code null} and there
     * is no input device
     */
    @Override
    public Mixer getMixer(Mixer.Info info) {
        if (info == null) {
            var infos = getMixerInfo();
            for (var candidate : infos) {
                if (!((CaptureMixerInfo) candidate).loopback()) {
                    return CaptureMixers.mixer((CaptureMixerInfo) candidate);
                }
            }
            throw new IllegalArgumentException("no input device");
        }
        if (!(info instanceof CaptureMixerInfo device)) {
            throw new IllegalArgumentException("not a Smalt mixer: " + Objects.toString(info));
        }
        return CaptureMixers.mixer(device);
    }

    /**
     * Returns whether {@code smalt-capture} is present.
     *
     * @return {@code true} when its audio device class is visible to this class
     */
    private static boolean isCapturePresent() {
        try {
            Class.forName("com.github.auties00.smalt.capture.audio.AudioDevices", false,
                    SmaltMixerProvider.class.getClassLoader());
            return true;
        } catch (ClassNotFoundException | LinkageError exception) {
            return false;
        }
    }
}
