package com.github.auties00.smalt.capture.internal.macos;

import com.github.auties00.smalt.capture.internal.Native;

import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.util.concurrent.locks.LockSupport;

import static java.lang.foreign.ValueLayout.ADDRESS;
import static java.lang.foreign.ValueLayout.JAVA_INT;

/**
 * A silent client of an output device that this process runs for the length of a playback unit's restart, so the
 * device keeps running while the unit stops and starts.
 *
 * <p>When the stopping unit is the device's only client, the device stops and starts with it, and a process tap of
 * the device gets no callback for 0.4 to 0.9 seconds on the macOS runners (tap soak 50470063876); with another client
 * running it hears the unit again after about 0.2 seconds. The placeholder is an {@code AudioDeviceIOProc} of this
 * process that writes zeros to every output buffer and has the device's input streams turned off, so it plays only
 * silence and never records. It exists only from just before the unit stops until the unit fills a buffer again, so
 * it costs nothing while no unit restarts. It does not take the device's hog mode and does not open on a device that
 * another process holds exclusively; when it cannot open, the restart goes ahead without it.
 */
@SuppressWarnings("restricted")
final class CoreAudioPlaceholder implements AutoCloseable {
    /**
     * The registry resolving callback keys to placeholders.
     */
    private static final CallbackRegistry REGISTRY = new CallbackRegistry();

    /**
     * The upcall stub of the I/O callback.
     */
    private static final MemorySegment IO_PROC = stub();

    /**
     * The longest wait for the first callback after the start, in nanoseconds: a few I/O cycles.
     */
    private static final long FIRST_CALLBACK_NANOS = 100_000_000L;

    /**
     * The size of the header of {@code AudioBufferList}, up to its first {@code AudioBuffer}.
     */
    private static final long LIST_HEADER = 8;

    /**
     * The size of {@code AudioBuffer}.
     */
    private static final long BUFFER_SIZE = 16;

    /**
     * The most buffers zeroed in a list, a guard against a corrupt count.
     */
    private static final int MAX_BUFFERS = 256;

    /**
     * The size of the fields of {@code AudioHardwareIOProcStreamUsage} before {@code mStreamIsOn}.
     */
    private static final long USAGE_HEADER = 12;

    /**
     * The device.
     */
    private final int object;

    /**
     * The memory of the callback's identifier.
     */
    private final Arena arena = Arena.ofShared();

    /**
     * The callback key of this placeholder.
     */
    private final long key = REGISTRY.register(this);

    /**
     * The I/O callback's identifier, or the null pointer.
     */
    private MemorySegment ioProc = MemorySegment.NULL;

    /**
     * Whether the I/O callback has run.
     */
    private volatile boolean called;

    private CoreAudioPlaceholder(int object) {
        this.object = object;
    }

    /**
     * Starts a placeholder on a device, and waits a few I/O cycles for its first callback.
     *
     * @param object the device's audio object
     * @return the running placeholder, or {@code null} when another process holds the device exclusively or the
     * device refuses the callback
     */
    static CoreAudioPlaceholder open(int object) {
        var owner = CoreAudio.intProperty(object, CoreAudio.HOG_MODE, CoreAudio.SCOPE_GLOBAL, CoreAudioHog.NO_OWNER);
        if (owner != CoreAudioHog.NO_OWNER && owner != ProcessHandle.current().pid()) {
            return null;
        }
        var placeholder = new CoreAudioPlaceholder(object);
        if (!placeholder.start()) {
            placeholder.close();
            return null;
        }
        var deadline = System.nanoTime() + FIRST_CALLBACK_NANOS;
        while (!placeholder.called && System.nanoTime() < deadline) {
            LockSupport.parkNanos(1_000_000L);
        }
        return placeholder;
    }

    /**
     * Creates the callback, turns the device's input streams off for it and starts it.
     *
     * @return whether it runs
     */
    private boolean start() {
        var slot = arena.allocate(ADDRESS);
        if (CoreAudio.createIoProc(object, IO_PROC, MemorySegment.ofAddress(key), slot) != 0) {
            return false;
        }
        ioProc = slot.get(ADDRESS, 0);
        return inputOff() && CoreAudio.startDevice(object, ioProc) == 0;
    }

    /**
     * Turns off every input stream of the device for the callback ({@code kAudioDevicePropertyIOProcStreamUsage}),
     * so it records nothing.
     *
     * @return whether the device has no input stream left on for it
     */
    private boolean inputOff() {
        var address = CoreAudio.address(arena, CoreAudio.IO_PROC_STREAM_USAGE, CoreAudio.SCOPE_INPUT);
        var size = CoreAudio.propertySize(object, address, arena);
        if (size < 0) {
            // no such property: safe only for a device without input
            return CoreAudioDevices.channels(object, CoreAudio.SCOPE_INPUT) == 0;
        }
        if (size < USAGE_HEADER) {
            return false;
        }
        var usage = arena.allocate(size, 8);
        usage.set(ADDRESS, 0, ioProc);
        if (CoreAudio.property(object, address, usage, arena) < USAGE_HEADER) {
            return false;
        }
        var streams = Math.min(usage.get(JAVA_INT, 8), (int) ((size - USAGE_HEADER) / 4));
        if (streams <= 0) {
            return true;
        }
        for (var i = 0; i < streams; i++) {
            usage.set(JAVA_INT, USAGE_HEADER + 4L * i, 0);
        }
        return CoreAudio.setProperty(object, address, usage.asSlice(0, USAGE_HEADER + 4L * streams)) == 0;
    }

    /**
     * Stops and destroys the callback.
     */
    @Override
    public void close() {
        REGISTRY.unregister(key);
        if (!ObjC.isNull(ioProc)) {
            CoreAudio.stopDevice(object, ioProc);
            CoreAudio.destroyIoProc(object, ioProc);
            ioProc = MemorySegment.NULL;
        }
        arena.close();
    }

    /**
     * Implements the I/O callback: zeros every output buffer. It touches memory only within the bounds the list
     * gives, so it does not throw into CoreAudio's I/O thread.
     *
     * @param device the device's audio object, unused
     * @param now the current time
     * @param input the captured buffers, none
     * @param inputTime the time of the captured buffers
     * @param output the output buffers
     * @param outputTime the time of the output buffers
     * @param client the placeholder's key
     * @return {@code noErr}
     */
    private static int onIo(int device, MemorySegment now, MemorySegment input, MemorySegment inputTime, MemorySegment output,
                            MemorySegment outputTime, MemorySegment client) {
        if (output.address() != 0) {
            var buffers = Math.clamp(output.reinterpret(LIST_HEADER).get(JAVA_INT, 0), 0, MAX_BUFFERS);
            var list = output.reinterpret(LIST_HEADER + buffers * BUFFER_SIZE);
            for (var i = 0; i < buffers; i++) {
                var offset = LIST_HEADER + i * BUFFER_SIZE;
                var data = list.get(ADDRESS, offset + 8);
                var bytes = Integer.toUnsignedLong(list.get(JAVA_INT, offset + 4));
                if (data.address() != 0 && bytes > 0) {
                    data.reinterpret(bytes).fill((byte) 0);
                }
            }
        }
        var placeholder = REGISTRY.lookup(client.address(), CoreAudioPlaceholder.class);
        if (placeholder != null && !placeholder.called) {
            placeholder.called = true;
        }
        return 0;
    }

    /**
     * Creates the upcall stub of the I/O callback.
     *
     * @return the stub, in process-lifetime memory
     */
    private static MemorySegment stub() {
        try {
            var handle = MethodHandles.lookup().findStatic(CoreAudioPlaceholder.class, "onIo", MethodType.methodType(int.class,
                    int.class, MemorySegment.class, MemorySegment.class, MemorySegment.class, MemorySegment.class,
                    MemorySegment.class, MemorySegment.class));
            return Native.LINKER.upcallStub(handle, CoreAudio.IO_PROC, Arena.global());
        } catch (ReflectiveOperationException exception) {
            throw Native.rethrow(exception);
        }
    }
}
