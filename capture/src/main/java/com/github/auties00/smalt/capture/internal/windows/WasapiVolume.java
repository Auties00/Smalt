package com.github.auties00.smalt.capture.internal.windows;

import com.github.auties00.smalt.capture.audio.AudioDevice;
import com.github.auties00.smalt.capture.exception.CaptureException;
import com.github.auties00.smalt.capture.internal.Native;

import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.MemorySegment;
import java.lang.invoke.MethodHandle;

import static java.lang.foreign.ValueLayout.ADDRESS;
import static java.lang.foreign.ValueLayout.JAVA_FLOAT;
import static java.lang.foreign.ValueLayout.JAVA_INT;

/**
 * Reads and sets the master volume and mute of an endpoint through its {@code IAudioEndpointVolume}.
 *
 * <p>Each request runs on a short-lived thread of the COM multithreaded apartment ({@link Apartment}),
 * which opens the endpoint by its id, activates the interface, makes one call and releases both. The
 * level is the master volume level scalar, the position of the endpoint's slider in the Windows
 * volume mixer from {@code 0} to {@code 1}; setting it keeps the balance of the channels. A change
 * passes no event context, so other applications' {@code IAudioEndpointVolumeCallback}s see it as
 * the user's own.
 */
final class WasapiVolume {
    /**
     * Invokes {@code HRESULT f(this, float, LPCGUID)}: {@code IAudioEndpointVolume::SetMasterVolumeLevelScalar}.
     */
    private static final MethodHandle P_FP = Native.LINKER.downcallHandle(
            FunctionDescriptor.of(JAVA_INT, ADDRESS, JAVA_FLOAT, ADDRESS));

    private WasapiVolume() {
        throw new AssertionError();
    }

    /**
     * Reads the master volume level scalar.
     *
     * @param device the endpoint
     * @return the level from {@code 0} to {@code 1}
     * @throws CaptureException if the endpoint is gone or the call fails
     */
    static float volume(AudioDevice device) throws CaptureException {
        return call(device, (control, arena) -> {
            var level = arena.allocate(JAVA_FLOAT);
            Wasapi.check(Com.call(control, Wasapi.VOLUME_GET_MASTER_SCALAR, level), "IAudioEndpointVolume::GetMasterVolumeLevelScalar");
            return level.get(JAVA_FLOAT, 0);
        });
    }

    /**
     * Sets the master volume level scalar.
     *
     * @param device the endpoint
     * @param volume the level from {@code 0} to {@code 1}
     * @throws CaptureException if the endpoint is gone or the call fails
     */
    static void setVolume(AudioDevice device, float volume) throws CaptureException {
        call(device, (control, _) -> {
            int result;
            try {
                result = (int) P_FP.invokeExact(Com.method(control, Wasapi.VOLUME_SET_MASTER_SCALAR), control, volume, MemorySegment.NULL);
            } catch (Throwable throwable) {
                throw Native.rethrow(throwable);
            }
            Wasapi.check(result, "IAudioEndpointVolume::SetMasterVolumeLevelScalar");
            return null;
        });
    }

    /**
     * Reads the mute.
     *
     * @param device the endpoint
     * @return whether it is muted
     * @throws CaptureException if the endpoint is gone or the call fails
     */
    static boolean muted(AudioDevice device) throws CaptureException {
        return call(device, (control, arena) -> {
            var muted = arena.allocate(JAVA_INT);
            Wasapi.check(Com.call(control, Wasapi.VOLUME_GET_MUTE, muted), "IAudioEndpointVolume::GetMute");
            return muted.get(JAVA_INT, 0) != 0;
        });
    }

    /**
     * Sets the mute.
     *
     * @param device the endpoint
     * @param muted whether it is muted
     * @throws CaptureException if the endpoint is gone or the call fails
     */
    static void setMuted(AudioDevice device, boolean muted) throws CaptureException {
        call(device, (control, _) -> {
            Wasapi.check(Com.call(control, Wasapi.VOLUME_SET_MUTE, muted ? 1 : 0, MemorySegment.NULL), "IAudioEndpointVolume::SetMute");
            return null;
        });
    }

    /**
     * Runs one request on the endpoint's {@code IAudioEndpointVolume}, in the multithreaded apartment.
     *
     * @param device the endpoint
     * @param request receives the interface and the arena of the request's thread
     * @return the request's result
     */
    private static <T> T call(AudioDevice device, Request<T> request) throws CaptureException {
        return Apartment.call("smalt-audio-volume", () -> {
            try (var arena = Arena.ofConfined()) {
                var endpoint = WasapiDevices.open(device.id(), device.name(), arena);
                var control = MemorySegment.NULL;
                try {
                    control = Wasapi.activate(endpoint, Wasapi.IID_AUDIO_ENDPOINT_VOLUME, arena);
                    return request.run(control, arena);
                } finally {
                    Com.release(control);
                    Com.release(endpoint);
                }
            }
        });
    }

    /**
     * A request on an endpoint's volume interface.
     *
     * @param <T> the type of the result
     */
    @FunctionalInterface
    private interface Request<T> {
        /**
         * Runs the request.
         *
         * @param control the {@code IAudioEndpointVolume}
         * @param arena the arena of the request's thread
         * @return the result
         * @throws CaptureException if a call fails
         */
        T run(MemorySegment control, Arena arena) throws CaptureException;
    }
}
