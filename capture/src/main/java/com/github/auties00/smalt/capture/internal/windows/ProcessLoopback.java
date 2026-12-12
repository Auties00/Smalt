package com.github.auties00.smalt.capture.internal.windows;

import com.github.auties00.smalt.capture.exception.CaptureException;
import com.github.auties00.smalt.capture.internal.Native;

import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.MemorySegment;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static java.lang.foreign.ValueLayout.ADDRESS;
import static java.lang.foreign.ValueLayout.JAVA_INT;
import static java.lang.foreign.ValueLayout.JAVA_SHORT;

/**
 * Activates the audio client of a process loopback: the sound of one process tree, or of every process but
 * one tree, whatever output it plays on.
 *
 * <p>Following the documentation of {@code AUDIOCLIENT_ACTIVATION_PARAMS} and Microsoft's application
 * loopback sample, the client is activated with {@code ActivateAudioInterfaceAsync} ({@code mmdevapi.dll})
 * on the virtual device {@code VAD\Process_Loopback}, with a {@code VT_BLOB} property variant holding
 * {@code AUDIOCLIENT_ACTIVATION_TYPE_PROCESS_LOOPBACK}, the target process and whether its tree is included
 * or excluded. The activation completes on a system thread, which calls the
 * {@code IActivateAudioInterfaceCompletionHandler} of this class; the handler is agile
 * ({@code IAgileObject}), as the activation requires. The activated client has no mix format, so it is
 * initialized in the format the caller chooses, converted by the audio engine. Process loopbacks exist from
 * Windows 10 build 20348.
 */
final class ProcessLoopback {
    /**
     * The virtual device of process loopbacks, {@code VIRTUAL_AUDIO_DEVICE_PROCESS_LOOPBACK}.
     */
    private static final String DEVICE = "VAD\\Process_Loopback";

    /**
     * {@code AUDIOCLIENT_ACTIVATION_TYPE_PROCESS_LOOPBACK}.
     */
    private static final int ACTIVATION_TYPE_PROCESS_LOOPBACK = 1;

    /**
     * {@code PROCESS_LOOPBACK_MODE_INCLUDE_TARGET_PROCESS_TREE}.
     */
    private static final int MODE_INCLUDE_TREE = 0;

    /**
     * {@code PROCESS_LOOPBACK_MODE_EXCLUDE_TARGET_PROCESS_TREE}.
     */
    private static final int MODE_EXCLUDE_TREE = 1;

    /**
     * The size of {@code AUDIOCLIENT_ACTIVATION_PARAMS}: the activation type, then the process loopback
     * parameters (target process id, mode).
     */
    private static final long PARAMS_SIZE = 12;

    /**
     * {@code VT_BLOB}.
     */
    private static final short VT_BLOB = 65;

    /**
     * The offset of {@code blob.cbSize} in a {@code PROPVARIANT}.
     */
    private static final long BLOB_SIZE = 8;

    /**
     * The offset of {@code blob.pBlobData} in a {@code PROPVARIANT}.
     */
    private static final long BLOB_DATA = 16;

    /**
     * {@code IID_IActivateAudioInterfaceCompletionHandler}.
     */
    private static final MemorySegment IID_COMPLETION_HANDLER = Com.guid("41D949AB-9862-444A-80F6-C261334DA5EB");

    /**
     * {@code IID_IAgileObject}.
     */
    private static final MemorySegment IID_AGILE_OBJECT = Com.guid("94EA2B94-E9CC-49E0-C0FF-EE64CA8F5B90");

    /**
     * The slot of {@code IActivateAudioInterfaceAsyncOperation::GetActivateResult}.
     */
    private static final int GET_ACTIVATE_RESULT = 3;

    /**
     * The longest wait for an activation to complete.
     */
    private static final long ACTIVATION_TIMEOUT_SECONDS = 10;

    /**
     * The latches of the pending activations, by the address of their operation; created by whichever of
     * the activating thread and the completion comes first.
     */
    private static final ConcurrentHashMap<Long, CountDownLatch> PENDING = new ConcurrentHashMap<>();

    /**
     * {@code ActivateAudioInterfaceAsync}, or {@code null} before Windows 8.
     */
    private static final MethodHandle ACTIVATE = Native.library("mmdevapi")
            .flatMap(library -> Native.optionalFunction(library, "ActivateAudioInterfaceAsync",
                    FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS, ADDRESS, ADDRESS, ADDRESS)))
            .orElse(null);

    /**
     * The one completion handler object, shared by every activation; it lives as long as the process.
     */
    private static final MemorySegment HANDLER = handler();

    private ProcessLoopback() {
        throw new AssertionError();
    }

    /**
     * Activates the audio client of a process loopback; called on a thread of the COM multithreaded
     * apartment.
     *
     * @param processId the target process
     * @param include {@code true} to capture the tree of the target process, {@code false} to capture
     * every process but that tree
     * @param arena the arena of the calling thread
     * @return the {@code IAudioClient}, which the caller releases
     * @throws CaptureException.Unsupported if the system has no process loopback
     * @throws CaptureException if the activation fails
     */
    static MemorySegment activate(long processId, boolean include, Arena arena)
            throws CaptureException {
        if (ACTIVATE == null) {
            throw unsupported("ActivateAudioInterfaceAsync is missing");
        }
        var params = arena.allocate(PARAMS_SIZE, 4);
        params.set(JAVA_INT, 0, ACTIVATION_TYPE_PROCESS_LOOPBACK);
        params.set(JAVA_INT, 4, (int) processId);
        params.set(JAVA_INT, 8, include ? MODE_INCLUDE_TREE : MODE_EXCLUDE_TREE);
        var variant = arena.allocate(Wasapi.PROPVARIANT_SIZE, 8);
        variant.set(JAVA_SHORT, 0, VT_BLOB);
        variant.set(JAVA_INT, BLOB_SIZE, (int) PARAMS_SIZE);
        variant.set(ADDRESS, BLOB_DATA, params);
        var device = arena.allocateFrom(DEVICE + '\0', StandardCharsets.UTF_16LE);
        var slot = arena.allocate(ADDRESS);
        int result;
        try {
            result = (int) ACTIVATE.invokeExact(device, Wasapi.IID_AUDIO_CLIENT, variant, HANDLER, slot);
        } catch (Throwable throwable) {
            throw Native.rethrow(throwable);
        }
        if (result < 0) {
            throw result == Wasapi.E_NOTFOUND || result == Com.E_NOTIMPL || result == Com.E_INVALIDARG
                    ? unsupported(String.format("the activation failed (0x%08X)", result))
                    : Com.failure("ActivateAudioInterfaceAsync",
                            "cannot capture the sound of a process: ActivateAudioInterfaceAsync failed", result);
        }
        var operation = slot.get(ADDRESS, 0);
        try {
            await(operation);
            var outcome = arena.allocate(JAVA_INT);
            slot.set(ADDRESS, 0, MemorySegment.NULL);
            Wasapi.check(Com.call(operation, GET_ACTIVATE_RESULT, outcome, slot),
                    "IActivateAudioInterfaceAsyncOperation::GetActivateResult");
            var activated = outcome.get(JAVA_INT, 0);
            var client = slot.get(ADDRESS, 0);
            if (activated < 0) {
                Com.release(client);
                throw activated == Com.E_NOTIMPL || activated == Com.E_INVALIDARG || activated == Wasapi.E_NOTFOUND
                        ? unsupported(String.format("the activation failed (0x%08X)", activated))
                        : Com.failure("ActivateAudioInterfaceAsync", "cannot capture the sound of a process", activated);
            }
            return client;
        } finally {
            PENDING.remove(operation.address());
            Com.release(operation);
        }
    }

    /**
     * Waits until an activation completes.
     *
     * @param operation the {@code IActivateAudioInterfaceAsyncOperation}
     * @throws CaptureException if it does not complete in time
     */
    private static void await(MemorySegment operation) throws CaptureException.DeviceFailure {
        var latch = PENDING.computeIfAbsent(operation.address(), _ -> new CountDownLatch(1));
        var interrupted = false;
        try {
            while (true) {
                try {
                    if (!latch.await(ACTIVATION_TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
                        throw new CaptureException.DeviceFailure("ActivateAudioInterfaceAsync",
                                "timed out activating the sound capture of a process");
                    }
                    return;
                } catch (InterruptedException exception) {
                    interrupted = true;
                }
            }
        } finally {
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
        }
    }

    /**
     * Returns the refusal of a system without process loopbacks.
     *
     * @param reason the detail
     * @return the exception
     */
    private static CaptureException.Unsupported unsupported(String reason) {
        return new CaptureException.Unsupported("process sound capture",
                "capturing the sound of one process needs the process loopback of Windows 10 build 20348 or later: "
                + reason);
    }

    /**
     * Builds the completion handler object: a pointer to its virtual table.
     *
     * @return the object
     */
    private static MemorySegment handler() {
        var lookup = MethodHandles.lookup();
        var table = Arena.global().allocate(ADDRESS, 4);
        try {
            table.setAtIndex(ADDRESS, 0, stub(lookup, "queryInterface", MethodType.methodType(int.class,
                    MemorySegment.class, MemorySegment.class, MemorySegment.class), FunctionDescriptor.of(JAVA_INT,
                    ADDRESS, ADDRESS, ADDRESS)));
            var count = FunctionDescriptor.of(JAVA_INT, ADDRESS);
            table.setAtIndex(ADDRESS, 1, stub(lookup, "addRef", MethodType.methodType(int.class, MemorySegment.class), count));
            table.setAtIndex(ADDRESS, 2, stub(lookup, "release", MethodType.methodType(int.class, MemorySegment.class), count));
            table.setAtIndex(ADDRESS, 3, stub(lookup, "activateCompleted", MethodType.methodType(int.class,
                    MemorySegment.class, MemorySegment.class), FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS)));
        } catch (ReflectiveOperationException exception) {
            throw new IllegalStateException(exception);
        }
        var object = Arena.global().allocate(ADDRESS);
        object.set(ADDRESS, 0, table);
        return object;
    }

    private static MemorySegment stub(MethodHandles.Lookup lookup, String name, MethodType type,
                                      FunctionDescriptor descriptor) throws ReflectiveOperationException {
        return Native.LINKER.upcallStub(lookup.findStatic(ProcessLoopback.class, name, type), descriptor, Arena.global());
    }

    private static int queryInterface(MemorySegment self, MemorySegment iid, MemorySegment result) {
        try {
            var slot = result.reinterpret(ADDRESS.byteSize());
            var requested = iid.reinterpret(16);
            if (Com.sameGuid(requested, Wasapi.IID_UNKNOWN) || Com.sameGuid(requested, IID_COMPLETION_HANDLER)
                || Com.sameGuid(requested, IID_AGILE_OBJECT)) {
                slot.set(ADDRESS, 0, self);
                return 0;
            }
            slot.set(ADDRESS, 0, MemorySegment.NULL);
            return Com.E_NOINTERFACE;
        } catch (Throwable throwable) {
            return Com.E_NOINTERFACE;
        }
    }

    private static int addRef(MemorySegment self) {
        return 1;
    }

    private static int release(MemorySegment self) {
        return 1;
    }

    private static int activateCompleted(MemorySegment self, MemorySegment operation) {
        try {
            PENDING.computeIfAbsent(operation.address(), _ -> new CountDownLatch(1)).countDown();
        } catch (Throwable ignored) {
            // an upcall must never throw into the native caller
        }
        return 0;
    }
}
