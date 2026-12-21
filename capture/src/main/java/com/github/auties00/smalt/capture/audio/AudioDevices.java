package com.github.auties00.smalt.capture.audio;

import com.github.auties00.smalt.capture.exception.CaptureException;
import com.github.auties00.smalt.capture.internal.audio.AudioBackend;
import com.github.auties00.smalt.capture.internal.audio.DeviceEventHub;
import com.github.auties00.smalt.capture.internal.audio.ProcessLoopbackDevice;
import com.github.auties00.smalt.internal.check.Checks;

import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * Lists and opens the microphones and speakers of the running computer.
 *
 * <p>Audio devices are reached through the operating system's own APIs, called with the Foreign
 * Function and Memory API, and no bundled native library: WASAPI on Windows, CoreAudio (the HAL
 * output audio unit) on macOS, ALSA on Linux, where the {@code default} device reaches PulseAudio
 * or PipeWire through their ALSA plugins, together with the sinks and sources of a running
 * PulseAudio or PipeWire sound server, whose identifiers start with {@code pulse:} and whose defaults
 * are then the default devices. On a platform without a backend the lists are empty and
 * opening a device raises {@link CaptureException.Unsupported}. This class is thread-safe.
 *
 * <p>The {@link CaptureException} of a device that cannot be opened tells the reasons a caller can act on
 * apart: the device is gone ({@link CaptureException.DeviceUnavailable}), another stream holds it exclusively
 * ({@link CaptureException.DeviceBusy}), the system or the user refused access
 * ({@link CaptureException.AccessDenied}), or the request cannot be served
 * ({@link CaptureException.Unsupported}); anything else is a {@link CaptureException.DeviceFailure}. A session
 * never continues on another device than the one it was opened on, so it fails when that is removed; only the
 * Linux devices that stand for the sound server's default ({@code default}, {@code pulse} and {@code pipewire})
 * follow a change of it.
 *
 * <p>A Bluetooth headset switches from its stereo profile to its hands-free one when its microphone opens, and back,
 * which on some systems removes one output of the headset and adds another. A playback on it is on the same device
 * before and after the switch, so it goes on there, at the session's rate and channel count, after a short gap that
 * {@link AudioPlaybackSession} describes. The headset is recognized by its hardware, not by its name, and a session
 * ends when the headset does not come back within a few seconds. This holds in the {@linkplain AudioShareMode#SHARED
 * shared} mode, and for playback only: a capture, also one of a loopback, ends with the device it was opened on.
 *
 * <p>An input is captured with {@link #openCapture(AudioDevice.Input, AudioStreamOptions)}, an
 * output played with {@link #openPlayback(AudioDevice.Output, AudioStreamOptions)}, and on
 * Windows, on macOS 14.2 and later and on Linux with a sound server the mix an output is playing
 * can be captured with {@link #openLoopback(AudioDevice.Output, AudioStreamOptions)}, and the sound
 * of one application, or of every application but one, with
 * {@link #openProcessLoopback(ProcessHandle, ProcessLoopbackMode, AudioStreamOptions)}. The master
 * volume and mute of a device are read and set with {@link #volume(AudioDevice)},
 * {@link #setVolume(AudioDevice, float)}, {@link #muted(AudioDevice)} and
 * {@link #setMuted(AudioDevice, boolean)}. Changes of
 * the default devices and devices plugged in or removed reach the {@link AudioDeviceListener}s added with
 * {@link #addListener(AudioDeviceListener)}.
 *
 * <p>Listing the devices probes the formats of every device, which on Windows and Linux opens each
 * one; {@link #defaultInput()}, {@link #defaultOutput()}, {@link #input(String)} and
 * {@link #output(String)} probe only the device they return.
 *
 * <p>Echo cancellation needs the delay between a far-end frame handed to the speaker and its echo
 * in the microphone signal. A playback session reports how long a frame written now waits before
 * it is heard ({@link AudioPlaybackSession#delayMicros()}), a capture session how long ago the
 * frames it just returned were recorded ({@link AudioCaptureSession#delayMicros()}); their sum is
 * the stream delay of a voice processor such as Smalt's {@code VoiceProcessor} (artifact
 * {@code smalt-audio}), which takes 10 ms frames at 16 kHz:
 * {@snippet :
 * var options = AudioStreamOptions.forVoice(); // 16 kHz mono, 10 ms periods
 * var speaker = AudioDevices.openPlayback(AudioDevices.defaultOutput().orElseThrow(), options);
 * var microphone = AudioDevices.openCapture(AudioDevices.defaultInput().orElseThrow(), options);
 *
 * // render thread, once per 10 ms frame of far-end audio
 * renderDelay = speaker.delayMicros();          // a volatile field shared with the capture thread
 * processor.processRender(farEnd, 0);
 * speaker.write(farEnd, 0, 160);
 *
 * // capture thread
 * while (microphone.read(nearEnd, 0, 160) == 160) {
 *     processor.setStreamDelayMs((int) ((renderDelay + microphone.delayMicros()) / 1000));
 *     processor.processCapture(nearEnd, 0, nearEnd, 0);
 *     encode(nearEnd);
 * }
 * }
 * Both delays include the device buffers and the latency the driver reports, so the sum is
 * within a few milliseconds of the acoustic path; the echo canceller refines it from the signals.
 */
public final class AudioDevices {
    private AudioDevices() {
        throw new AssertionError();
    }

    /**
     * Lists the input devices with their formats.
     *
     * @return the active inputs, the system's default one first; empty when there is none
     * @throws CaptureException if the platform's device enumeration fails
     */
    public static List<AudioDevice.Input> inputs() throws CaptureException {
        return AudioBackend.current().inputs();
    }

    /**
     * Lists the output devices with their formats.
     *
     * @return the active outputs, the system's default one first; empty when there is none
     * @throws CaptureException if the platform's device enumeration fails
     */
    public static List<AudioDevice.Output> outputs() throws CaptureException {
        return AudioBackend.current().outputs();
    }

    /**
     * Returns the system's default input device.
     *
     * @return the device, or empty when there is none
     * @throws CaptureException if the platform's device enumeration fails
     */
    public static Optional<AudioDevice.Input> defaultInput() throws CaptureException {
        return AudioBackend.current().defaultInput();
    }

    /**
     * Returns the system's default output device.
     *
     * @return the device, or empty when there is none
     * @throws CaptureException if the platform's device enumeration fails
     */
    public static Optional<AudioDevice.Output> defaultOutput() throws CaptureException {
        return AudioBackend.current().defaultOutput();
    }

    /**
     * Returns the active input device with an identifier.
     *
     * @param id the identifier, as returned by {@link AudioDevice#id()}
     * @return the device, or empty when no active input has that identifier
     * @throws CaptureException if the platform's device enumeration fails
     */
    public static Optional<AudioDevice.Input> input(String id) throws CaptureException {
        Objects.requireNonNull(id, "id");
        return AudioBackend.current().input(id);
    }

    /**
     * Returns the active output device with an identifier.
     *
     * @param id the identifier, as returned by {@link AudioDevice#id()}
     * @return the device, or empty when no active output has that identifier
     * @throws CaptureException if the platform's device enumeration fails
     */
    public static Optional<AudioDevice.Output> output(String id) throws CaptureException {
        Objects.requireNonNull(id, "id");
        return AudioBackend.current().output(id);
    }

    /**
     * Opens an input device with the default options.
     *
     * @param device the input device, as listed by {@link #inputs()}
     * @return the session, which the caller closes
     * @throws CaptureException if the device cannot be opened, for example because it
     * was removed
     * @throws CaptureException.Unsupported if audio capture is unavailable on this platform
     * @throws InterruptedException if the thread is interrupted while it waits for the device
     */
    public static AudioCaptureSession openCapture(AudioDevice.Input device)
            throws CaptureException, InterruptedException {
        return openCapture(device, AudioStreamOptions.defaults());
    }

    /**
     * Opens an input device.
     *
     * @param device the input device, as listed by {@link #inputs()}
     * @param options the stream options
     * @return the session, which the caller closes
     * @throws CaptureException if the device cannot be opened, for example because it
     * was removed or another application holds it exclusively
     * @throws CaptureException.Unsupported if audio capture is unavailable on this platform, the
     * device cannot run in the requested share mode and format, or {@code options} asks for
     * {@linkplain AudioStreamOptions#voiceProcessing() voice processing} in the exclusive mode or on a
     * device without it
     * @throws InterruptedException if the thread is interrupted while it waits for the device
     */
    public static AudioCaptureSession openCapture(AudioDevice.Input device, AudioStreamOptions options)
            throws CaptureException, InterruptedException {
        Objects.requireNonNull(device, "device");
        Objects.requireNonNull(options, "options");
        if (options.voiceProcessing() && options.shareMode() != AudioShareMode.SHARED) {
            throw new CaptureException.Unsupported("voice processing", "the operating system processes voice in the shared mode only");
        }
        return AudioBackend.current().openCapture(device, options);
    }

    /**
     * Opens an output device with the default options.
     *
     * @param device the output device, as listed by {@link #outputs()}
     * @return the session, which the caller closes
     * @throws CaptureException if the device cannot be opened, for example because it
     * was removed
     * @throws CaptureException.Unsupported if audio playback is unavailable on this platform
     * @throws InterruptedException if the thread is interrupted while it waits for the device
     */
    public static AudioPlaybackSession openPlayback(AudioDevice.Output device)
            throws CaptureException, InterruptedException {
        return openPlayback(device, AudioStreamOptions.defaults());
    }

    /**
     * Opens an output device.
     *
     * @param device the output device, as listed by {@link #outputs()}
     * @param options the stream options
     * @return the session, which the caller closes
     * @throws CaptureException if the device cannot be opened, for example because it
     * was removed or another application holds it exclusively
     * @throws CaptureException.Unsupported if audio playback is unavailable on this platform, the
     * device cannot run in the requested share mode and format, or {@code options} asks for
     * {@linkplain AudioStreamOptions#voiceProcessing() voice processing}, which applies to captures only
     * @throws InterruptedException if the thread is interrupted while it waits for the device
     */
    public static AudioPlaybackSession openPlayback(AudioDevice.Output device, AudioStreamOptions options)
            throws CaptureException, InterruptedException {
        Objects.requireNonNull(device, "device");
        Objects.requireNonNull(options, "options");
        if (options.voiceProcessing()) {
            throw new CaptureException.Unsupported("voice processing", "voice processing applies to the capture of an input device, not to a playback");
        }
        return AudioBackend.current().openPlayback(device, options);
    }

    /**
     * Opens the loopback of an output device with the default options.
     *
     * @param device the output device
     * @return the session, which the caller closes
     * @throws CaptureException if the device cannot be opened
     * @throws CaptureException.Unsupported if the platform has no loopback capture (macOS before 14.2
     * and Linux without a PulseAudio or PipeWire sound server)
     * @throws InterruptedException if the thread is interrupted while it waits for the device
     * @see #openLoopback(AudioDevice.Output, AudioStreamOptions)
     */
    public static AudioCaptureSession openLoopback(AudioDevice.Output device)
            throws CaptureException, InterruptedException {
        return openLoopback(device, AudioStreamOptions.defaults());
    }

    /**
     * Opens the loopback of an output device: a capture of the mix the device is playing, from
     * every application.
     *
     * <p>The loopback delivers audio only while something plays on the device; while the device is
     * silent the session's reads wait, except that on macOS it delivers silence while a client keeps
     * the device running without playing anything, and on Linux while the sink is idle but not yet
     * suspended. The share mode of {@code options} must be {@link AudioShareMode#SHARED}.
     *
     * <p>On macOS the loopback is a process tap of the device's first output stream, and needs the
     * user's System Audio Recording permission: the system asks for it the first time, on behalf of
     * the application (a bundled application declares {@code NSAudioCaptureUsageDescription}), and
     * until the user answers this method waits, for a time the system bounds, and the session's reads
     * wait until the answer or until the session is closed. Once the user has refused, this method
     * throws {@link CaptureException.AccessDenied}, and so do the reads of a session still waiting for
     * the answer.
     *
     * @apiNote A loopback is the exact far-end reference of an echo canceller when the far-end
     * audio is mixed with other sounds the user hears, at the cost of the mixer's delay.
     *
     * @param device the output device
     * @param options the stream options
     * @return the session, which the caller closes
     * @throws CaptureException if the device cannot be opened
     * @throws CaptureException.Unsupported if the platform has no loopback capture (macOS before 14.2
     * and Linux without a PulseAudio or PipeWire sound server), no sink
     * of the sound server plays to {@code device}, or {@code options} asks for the exclusive mode or
     * {@linkplain AudioStreamOptions#voiceProcessing() voice processing}
     * @throws InterruptedException if the thread is interrupted while it waits for the device
     */
    public static AudioCaptureSession openLoopback(AudioDevice.Output device, AudioStreamOptions options)
            throws CaptureException, InterruptedException {
        Objects.requireNonNull(device, "device");
        Objects.requireNonNull(options, "options");
        if (options.voiceProcessing()) {
            throw new CaptureException.Unsupported("voice processing", "voice processing applies to the capture of an input device, not to a loopback");
        }
        return AudioBackend.current().openLoopback(device, options);
    }

    /**
     * Opens the loopback of a process tree with the default options.
     *
     * @param process the target process
     * @param mode whether the sound of the target's tree is recorded or left out
     * @return the session, which the caller closes
     * @throws CaptureException if the loopback cannot be opened
     * @throws CaptureException.Unsupported if the platform has no process loopback
     * @throws InterruptedException if the thread is interrupted while it waits for the device
     * @see #openProcessLoopback(ProcessHandle, ProcessLoopbackMode, AudioStreamOptions)
     */
    public static AudioCaptureSession openProcessLoopback(ProcessHandle process, ProcessLoopbackMode mode)
            throws CaptureException, InterruptedException {
        return openProcessLoopback(process, mode, AudioStreamOptions.defaults());
    }

    /**
     * Opens the loopback of a process tree: a capture of the sound the target process and its
     * descendants play ({@link ProcessLoopbackMode#INCLUDE_TREE}), or of the sound every other process
     * plays ({@link ProcessLoopbackMode#EXCLUDE_TREE}).
     *
     * <p>The session's {@linkplain AudioCaptureSession#device() device} is an output that names what it
     * records, with the identifier {@code process-loopback:include:<pid>} or
     * {@code process-loopback:exclude:<pid>} and no listed format; it is not one of {@link #outputs()}.
     * The rate and channel count left to the device are those of the default output. Like
     * {@link #openLoopback(AudioDevice.Output, AudioStreamOptions) a device loopback}, the session
     * delivers audio only while the recorded processes play, and the share mode of {@code options} must
     * be {@link AudioShareMode#SHARED}.
     *
     * <p>What each platform records:
     * <ul>
     *   <li>Windows build 20348 (Windows 11, Windows Server 2022) and later: the process loopback of the audio engine
     *   ({@code AUDIOCLIENT_ACTIVATION_TYPE_PROCESS_LOOPBACK}), on every output, with the processes the
     *   tree gains while the session runs.</li>
     *   <li>macOS 14.2 and later: a process tap ({@code CATapDescription}) of the default output's
     *   first stream, of the processes of the tree that have opened audio, following those that open
     *   it while the session runs, with the System Audio Recording permission described at
     *   {@link #openLoopback(AudioDevice.Output, AudioStreamOptions)}.</li>
     *   <li>Linux with a PulseAudio or PipeWire sound server: a monitor of every playback stream (sink
     *   input) whose {@code application.process.id} is in the tree, or is not, on every sink, mixed by
     *   the session, following the streams that start, stop or move while it runs.</li>
     * </ul>
     *
     * @param process the target process
     * @param mode whether the sound of the target's tree is recorded or left out
     * @param options the stream options
     * @return the session, which the caller closes
     * @throws CaptureException if the loopback cannot be opened
     * @throws CaptureException.Unsupported if the platform has no process loopback (Windows before build
     * 20348, macOS before 14.2, Linux without a sound server), or
     * {@code options} asks for the exclusive mode or voice processing
     * @throws InterruptedException if the thread is interrupted while it waits for the device
     */
    public static AudioCaptureSession openProcessLoopback(ProcessHandle process, ProcessLoopbackMode mode, AudioStreamOptions options)
            throws CaptureException, InterruptedException {
        Objects.requireNonNull(process, "process");
        Objects.requireNonNull(mode, "mode");
        Objects.requireNonNull(options, "options");
        if (options.shareMode() != AudioShareMode.SHARED) {
            throw new CaptureException.Unsupported("exclusive loopback", "a loopback capture shares its device; use AudioShareMode.SHARED");
        }
        if (options.voiceProcessing()) {
            throw new CaptureException.Unsupported("voice processing", "voice processing applies to the capture of an input device, not to a loopback");
        }
        return AudioBackend.current().openProcessLoopback(process.pid(), mode, options);
    }

    /**
     * Returns the master volume of a device, as the operating system's volume control shows it.
     *
     * <p>The level is the position of the platform's volume slider, not a gain in decibels: the master
     * level scalar of Windows' {@code IAudioEndpointVolume}, the virtual main volume of macOS and, on
     * Linux, the volume of the PulseAudio or PipeWire sink or source relative to its normal level (that
     * of its loudest channel), which exceeds {@code 1} when the server amplifies.
     *
     * @param device a device of {@link #inputs()} or {@link #outputs()}
     * @return the level, from {@code 0} (silent) to {@code 1} (full scale)
     * @throws CaptureException if the device was removed or the request fails
     * @throws CaptureException.Unsupported if the device has no volume control (a bare ALSA device on
     * Linux, a device whose driver has none on macOS, the device of a process loopback)
     */
    public static float volume(AudioDevice device) throws CaptureException {
        ProcessLoopbackDevice.requireEndpoint(Objects.requireNonNull(device, "device"));
        return AudioBackend.current().volume(device);
    }

    /**
     * Sets the master volume of a device, keeping the balance of its channels, as the operating
     * system's volume control does: every application on the device hears the change, which outlives
     * the process.
     *
     * @param device a device of {@link #inputs()} or {@link #outputs()}
     * @param volume the level, from {@code 0} (silent) to {@code 1} (full scale), on the scale of
     * {@link #volume(AudioDevice)}
     * @throws IllegalArgumentException if {@code volume} is NaN or outside {@code [0, 1]}
     * @throws CaptureException if the device was removed or the request fails
     * @throws CaptureException.Unsupported if the device has no volume control
     */
    public static void setVolume(AudioDevice device, float volume) throws CaptureException {
        Objects.requireNonNull(device, "device");
        Checks.inRange("volume", volume, 0.0, 1.0);
        ProcessLoopbackDevice.requireEndpoint(device);
        AudioBackend.current().setVolume(device, volume);
    }

    /**
     * Returns whether a device is muted.
     *
     * @param device a device of {@link #inputs()} or {@link #outputs()}
     * @return whether it is muted
     * @throws CaptureException if the device was removed or the request fails
     * @throws CaptureException.Unsupported if the device has no mute control (a bare ALSA device on Linux,
     * a device whose driver has none on macOS, the device of a process loopback)
     */
    public static boolean muted(AudioDevice device) throws CaptureException {
        ProcessLoopbackDevice.requireEndpoint(Objects.requireNonNull(device, "device"));
        return AudioBackend.current().muted(device);
    }

    /**
     * Mutes or unmutes a device, as the operating system's mute control does; like
     * {@link #setVolume(AudioDevice, float)}, the change applies to every application and outlives the
     * process.
     *
     * @param device a device of {@link #inputs()} or {@link #outputs()}
     * @param muted whether it is muted
     * @throws CaptureException if the device was removed or the request fails
     * @throws CaptureException.Unsupported if the device has no mute control
     */
    public static void setMuted(AudioDevice device, boolean muted) throws CaptureException {
        ProcessLoopbackDevice.requireEndpoint(Objects.requireNonNull(device, "device"));
        AudioBackend.current().setMuted(device, muted);
    }

    /**
     * Registers a listener of device changes.
     *
     * <p>The operating system's notifications start with the first listener and stop when the last
     * one is removed. Adding a listener twice delivers each event to it twice.
     *
     * @param listener the listener, called on the dispatch thread
     * @throws CaptureException if the platform's notifications cannot be started
     */
    public static void addListener(AudioDeviceListener listener) throws CaptureException {
        DeviceEventHub.instance().add(Objects.requireNonNull(listener, "listener"));
    }

    /**
     * Unregisters a listener of device changes; an unknown listener is ignored.
     *
     * @param listener the listener to remove
     */
    public static void removeListener(AudioDeviceListener listener) {
        DeviceEventHub.instance().remove(Objects.requireNonNull(listener, "listener"));
    }
}
