package com.github.auties00.smalt.capture.internal.macos;

import com.github.auties00.smalt.capture.audio.AudioCaptureSession;
import com.github.auties00.smalt.capture.audio.AudioDevice;
import com.github.auties00.smalt.capture.audio.AudioDeviceEvent;
import com.github.auties00.smalt.capture.audio.AudioPlaybackSession;
import com.github.auties00.smalt.capture.audio.AudioStreamOptions;
import com.github.auties00.smalt.capture.audio.ProcessLoopbackMode;
import com.github.auties00.smalt.capture.exception.CaptureException;
import com.github.auties00.smalt.capture.internal.Native;
import com.github.auties00.smalt.capture.internal.audio.AudioBackend;
import com.github.auties00.smalt.capture.internal.audio.PollingDeviceWatch;
import com.github.auties00.smalt.capture.internal.audio.ProcessLoopbackDevice;

import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.time.Duration;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.function.Consumer;
import java.util.stream.IntStream;

/**
 * Implements audio devices on macOS 11 and later with CoreAudio.
 *
 * <p>Devices are the audio objects of the hardware abstraction layer, listed by
 * {@link CoreAudioDevices} and identified by their UID; each session streams through its own HAL
 * output audio unit on CoreAudio's I/O thread ({@link CoreAudioStream}), an exclusive one under the
 * device's hog mode ({@link CoreAudioHog}), a capture with voice processing through the voice
 * processing unit, and a loopback or process loopback session reads a process tap
 * ({@link CoreAudioTap}, macOS 14.2 and later). Volume and mute are the device's own controls
 * ({@link CoreAudioVolume}). Device changes are found
 * by listing the devices again whenever CoreAudio reports a change of the device list or of a
 * default device (property listeners on the system object), and every
 * {@value #WATCH_INTERVAL_SECONDS} seconds in case a notification is missed.
 */
@SuppressWarnings("restricted")
public final class CoreAudioBackend implements AudioBackend {
    /**
     * The interval between two listings of the device watch without a notification, in seconds.
     */
    private static final int WATCH_INTERVAL_SECONDS = 5;

    /**
     * Constructs the backend; the frameworks are bound on first use.
     */
    public CoreAudioBackend() {
    }

    @Override
    public List<AudioDevice.Input> inputs() {
        return CoreAudioDevices.inputs();
    }

    @Override
    public List<AudioDevice.Output> outputs() {
        return CoreAudioDevices.outputs();
    }

    /**
     * {@inheritDoc}
     *
     * @implNote This implementation reads the channels and formats of the returned device only.
     */
    @Override
    public Optional<AudioDevice.Input> defaultInput() {
        return CoreAudioDevices.input(null);
    }

    /**
     * {@inheritDoc}
     *
     * @implNote This implementation reads the channels and formats of the returned device only.
     */
    @Override
    public Optional<AudioDevice.Output> defaultOutput() {
        return CoreAudioDevices.output(null);
    }

    /**
     * {@inheritDoc}
     *
     * @implNote This implementation reads the channels and formats of the returned device only.
     */
    @Override
    public Optional<AudioDevice.Input> input(String id) {
        return CoreAudioDevices.input(id);
    }

    /**
     * {@inheritDoc}
     *
     * @implNote This implementation reads the channels and formats of the returned device only.
     */
    @Override
    public Optional<AudioDevice.Output> output(String id) {
        return CoreAudioDevices.output(id);
    }

    @Override
    public AudioCaptureSession openCapture(AudioDevice.Input device, AudioStreamOptions options)
            throws CaptureException, InterruptedException {
        return CoreAudioStream.openCapture(device, options);
    }

    @Override
    public AudioPlaybackSession openPlayback(AudioDevice.Output device, AudioStreamOptions options)
            throws CaptureException, InterruptedException {
        return CoreAudioStream.openPlayback(device, options);
    }

    /**
     * {@inheritDoc}
     *
     * @throws CaptureException.AccessDenied if the user refused the System Audio Recording permission
     * @throws CaptureException.Unsupported if the system is older than macOS 14.2, which introduced
     * process taps, or {@code options} asks for the exclusive mode
     */
    @Override
    public AudioCaptureSession openLoopback(AudioDevice.Output device, AudioStreamOptions options)
            throws CaptureException {
        requireProcessTaps(CoreAudio.processTapsAvailable());
        requireTapPermission(CoreAudio.tapPermission());
        return CoreAudioTap.open(device, options);
    }

    /**
     * {@inheritDoc}
     *
     * @implNote This implementation taps the first stream of the default output for the processes of
     * the tree that are audio clients ({@code kAudioHardwarePropertyProcessObjectList}), read again
     * whenever that list changes.
     *
     * @throws CaptureException if there is no default output or the tap cannot be created
     * @throws CaptureException.AccessDenied if the user refused the System Audio Recording permission
     * @throws CaptureException.Unsupported if the system is older than macOS 14.2, which introduced
     * process taps
     */
    @Override
    public AudioCaptureSession openProcessLoopback(long processId, ProcessLoopbackMode mode, AudioStreamOptions options)
            throws CaptureException {
        requireProcessTaps(CoreAudio.processTapsAvailable());
        requireTapPermission(CoreAudio.tapPermission());
        var output = CoreAudioDevices.output(null).orElseThrow(() -> new CaptureException.DeviceUnavailable(
                "cannot capture the sound of a process: there is no default output"));
        var include = mode == ProcessLoopbackMode.INCLUDE_TREE;
        return CoreAudioTap.openProcesses(ProcessLoopbackDevice.of(processId, include), output, processId,
                processObjects(processId, CoreAudio.processObjects()), include, options);
    }

    /**
     * Selects the process objects of a process tree.
     *
     * @param processId the root of the tree
     * @param clients the audio clients, as {@link CoreAudio#processObjects()} lists them
     * @return the process objects whose process is the root or one of its descendants
     */
    static int[] processObjects(long processId, int[][] clients) {
        var tree = new HashSet<Long>();
        tree.add(processId);
        ProcessHandle.of(processId).ifPresent(root -> root.descendants().forEach(child -> tree.add(child.pid())));
        var objects = clients[0];
        var pids = clients[1];
        return IntStream.range(0, objects.length)
                .filter(i -> tree.contains((long) pids[i]))
                .map(i -> objects[i])
                .toArray();
    }

    @Override
    public float volume(AudioDevice device) throws CaptureException {
        return CoreAudioVolume.volume(device);
    }

    @Override
    public void setVolume(AudioDevice device, float volume) throws CaptureException {
        CoreAudioVolume.setVolume(device, volume);
    }

    @Override
    public boolean muted(AudioDevice device) throws CaptureException.Unsupported, CaptureException.DeviceUnavailable {
        return CoreAudioVolume.muted(device);
    }

    @Override
    public void setMuted(AudioDevice device, boolean muted) throws CaptureException {
        CoreAudioVolume.setMuted(device, muted);
    }

    /**
     * Fails on a system without process taps.
     *
     * @param available whether the system has them
     * @throws CaptureException.Unsupported if it has not
     */
    static void requireProcessTaps(boolean available) throws CaptureException.Unsupported {
        if (!available) {
            throw new CaptureException.Unsupported("loopback capture",
                    "loopback capture needs macOS 14.2 or later");
        }
    }

    /**
     * Fails when the user refused the permission.
     *
     * @param permission the state from {@link CoreAudio#tapPermission()}
     * @throws CaptureException.AccessDenied if the permission was refused
     */
    static void requireTapPermission(int permission) throws CaptureException.AccessDenied {
        if (permission == CoreAudio.TAP_PERMISSION_DENIED) {
            throw refused();
        }
    }

    /**
     * Returns the failure of a loopback the user refused the permission of.
     *
     * @return the failure, naming the permission
     */
    static CaptureException.AccessDenied refused() {
        return new CaptureException.AccessDenied(
                "the user refused this application the System Audio Recording permission (System Settings, Privacy & Security)");
    }

    @Override
    public DeviceWatch watch(Consumer<AudioDeviceEvent> sink) {
        var polling = new PollingDeviceWatch(this::inputs, this::outputs, sink, Duration.ofSeconds(WATCH_INTERVAL_SECONDS));
        return new ListenerWatch(polling);
    }

    /**
     * Pokes a polling watch from CoreAudio's change notifications.
     */
    private static final class ListenerWatch implements DeviceWatch {
        /**
         * The upcall stub of the listener.
         */
        private static final MemorySegment LISTENER = stub();

        /**
         * The registry resolving listener keys to watches.
         */
        private static final CallbackRegistry REGISTRY = new CallbackRegistry();

        /**
         * The properties listened to: the device list and both defaults.
         */
        private static final int[] SELECTORS = {CoreAudio.DEVICES, CoreAudio.DEFAULT_INPUT_DEVICE, CoreAudio.DEFAULT_OUTPUT_DEVICE};

        /**
         * The watch that lists and compares.
         */
        private final PollingDeviceWatch polling;

        /**
         * The memory of the property addresses.
         */
        private final Arena arena = Arena.ofShared();

        /**
         * The property addresses, parallel to {@link #SELECTORS}; {@code NULL} where registration
         * failed.
         */
        private final MemorySegment[] addresses = new MemorySegment[SELECTORS.length];

        /**
         * The listener key of this watch.
         */
        private final long key;

        /**
         * Registers the listeners.
         *
         * @param polling the watch to poke
         */
        ListenerWatch(PollingDeviceWatch polling) {
            this.polling = polling;
            this.key = REGISTRY.register(this);
            for (var i = 0; i < SELECTORS.length; i++) {
                var address = CoreAudio.address(arena, SELECTORS[i], CoreAudio.SCOPE_GLOBAL);
                addresses[i] = CoreAudio.addListener(CoreAudio.SYSTEM_OBJECT, address, LISTENER, MemorySegment.ofAddress(key)) == 0
                        ? address : MemorySegment.NULL;
            }
        }

        @Override
        public void close() {
            REGISTRY.unregister(key);
            for (var address : addresses) {
                if (!ObjC.isNull(address)) {
                    CoreAudio.removeListener(CoreAudio.SYSTEM_OBJECT, address, LISTENER, MemorySegment.ofAddress(key));
                }
            }
            polling.close();
            arena.close();
        }

        /**
         * Implements the property listener.
         *
         * @param object the system object
         * @param count the number of changed properties
         * @param changed the changed properties
         * @param client the watch's key
         * @return {@code noErr}
         */
        private static int onChanged(int object, int count, MemorySegment changed, MemorySegment client) {
            try {
                var watch = REGISTRY.lookup(client.address(), ListenerWatch.class);
                if (watch != null) {
                    watch.polling.poke();
                }
            } catch (Throwable ignored) {
                // an upcall must never throw into CoreAudio
            }
            return 0;
        }

        /**
         * Creates the upcall stub of the listener.
         *
         * @return the stub, in process-lifetime memory
         */
        private static MemorySegment stub() {
            try {
                var handle = MethodHandles.lookup().findStatic(ListenerWatch.class, "onChanged",
                        MethodType.methodType(int.class, int.class, int.class, MemorySegment.class, MemorySegment.class));
                return Native.LINKER.upcallStub(handle, CoreAudio.PROPERTY_LISTENER, Arena.global());
            } catch (ReflectiveOperationException exception) {
                throw new IllegalStateException(exception);
            }
        }
    }
}
