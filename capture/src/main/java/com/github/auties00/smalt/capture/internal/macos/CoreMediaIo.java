package com.github.auties00.smalt.capture.internal.macos;

import com.github.auties00.smalt.capture.exception.CaptureException;
import com.github.auties00.smalt.capture.internal.Native;

import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.MemoryLayout;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.StructLayout;
import java.lang.foreign.SymbolLookup;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;

import static java.lang.foreign.ValueLayout.ADDRESS;
import static java.lang.foreign.ValueLayout.JAVA_BYTE;
import static java.lang.foreign.ValueLayout.JAVA_INT;
import static java.lang.foreign.ValueLayout.JAVA_LONG;

/**
 * Calls the Core Media I/O device API ({@code CoreMediaIO.framework}) and the Core Video, Core Media and
 * Core Foundation functions that build the sample buffers a virtual camera's sink stream takes.
 *
 * <p>The device API is the C interface every Core Media I/O client uses: the system object
 * ({@code kCMIOObjectSystemObject}) lists the devices, a device lists its streams, and a stream whose
 * {@code kCMIOStreamPropertyDirection} is {@code 0} is an output, the sink stream a camera extension
 * declares for the application that feeds it. A client copies the stream's buffer queue
 * ({@code CMIOStreamCopyBufferQueue}), starts the stream ({@code CMIODeviceStartStream}) and enqueues
 * retained {@code CMSampleBuffer}s, which the extension dequeues and releases. The constants are those of
 * {@code CMIOHardwareObject.h}, {@code CMIOHardwareSystem.h}, {@code CMIOHardwareDevice.h} and
 * {@code CMIOHardwareStream.h}. This class loads the frameworks when it is initialized, which only happens
 * on macOS.
 */
@SuppressWarnings("restricted")
final class CoreMediaIo {
    /**
     * The install name of the framework.
     */
    private static final String FRAMEWORK = "/System/Library/Frameworks/CoreMediaIO.framework/Versions/A/CoreMediaIO";

    /**
     * The framework.
     */
    private static final SymbolLookup LIBRARY = Frameworks.load(FRAMEWORK);

    /**
     * Core Video.
     */
    private static final SymbolLookup CORE_VIDEO = Frameworks.load(Frameworks.CORE_VIDEO);

    /**
     * Core Media.
     */
    private static final SymbolLookup CORE_MEDIA = Frameworks.load(Frameworks.CORE_MEDIA);

    /**
     * Core Foundation.
     */
    private static final SymbolLookup CORE_FOUNDATION = Frameworks.load(Frameworks.CORE_FOUNDATION);

    /**
     * {@code kCMIOObjectSystemObject}: the object that lists the devices.
     */
    static final int SYSTEM_OBJECT = 1;

    /**
     * {@code kCMIOObjectPropertyScopeGlobal}.
     */
    static final int SCOPE_GLOBAL = FourCc.of("glob");

    /**
     * {@code kCMIOObjectPropertyElementMain}.
     */
    static final int ELEMENT_MAIN = 0;

    /**
     * {@code kCMIOHardwarePropertyDevices}: the {@code CMIODeviceID}s of the system.
     */
    static final int HARDWARE_DEVICES = FourCc.of("dev#");

    /**
     * {@code kCMIOObjectPropertyName}: a {@code CFStringRef} the caller releases.
     */
    static final int OBJECT_NAME = FourCc.of("lnam");

    /**
     * {@code kCMIODevicePropertyDeviceUID}: a {@code CFStringRef} the caller releases.
     */
    static final int DEVICE_UID = FourCc.of("uid ");

    /**
     * {@code kCMIODevicePropertyStreams}: the {@code CMIOStreamID}s of a device.
     */
    static final int DEVICE_STREAMS = FourCc.of("stm#");

    /**
     * {@code kCMIOStreamPropertyDirection}: {@code 0} for an output (sink) stream, {@code 1} for an input.
     */
    static final int STREAM_DIRECTION = FourCc.of("sdir");

    /**
     * {@code kCMIOStreamPropertyFormatDescription}: the current {@code CMFormatDescriptionRef}.
     */
    static final int STREAM_FORMAT = FourCc.of("pft ");

    /**
     * {@code kCMIOStreamPropertyFormatDescriptions}: a {@code CFArrayRef} of the formats the stream offers.
     */
    static final int STREAM_FORMATS = FourCc.of("pfta");

    /**
     * The layout of {@code CMIOObjectPropertyAddress}.
     */
    static final StructLayout PROPERTY_ADDRESS = MemoryLayout.structLayout(
            JAVA_INT.withName("mSelector"),
            JAVA_INT.withName("mScope"),
            JAVA_INT.withName("mElement"));

    /**
     * {@code OSStatus CMIOObjectGetPropertyDataSize(CMIOObjectID, const CMIOObjectPropertyAddress *, UInt32
     * qualifierDataSize, const void *qualifierData, UInt32 *dataSize)}.
     */
    private static final MethodHandle GET_SIZE = Native.function(LIBRARY, "CMIOObjectGetPropertyDataSize",
            FunctionDescriptor.of(JAVA_INT, JAVA_INT, ADDRESS, JAVA_INT, ADDRESS, ADDRESS));

    /**
     * {@code OSStatus CMIOObjectGetPropertyData(CMIOObjectID, const CMIOObjectPropertyAddress *, UInt32
     * qualifierDataSize, const void *qualifierData, UInt32 dataSize, UInt32 *dataUsed, void *data)}.
     */
    private static final MethodHandle GET_DATA = Native.function(LIBRARY, "CMIOObjectGetPropertyData",
            FunctionDescriptor.of(JAVA_INT, JAVA_INT, ADDRESS, JAVA_INT, ADDRESS, JAVA_INT, ADDRESS, ADDRESS));

    /**
     * {@code OSStatus CMIOObjectSetPropertyData(CMIOObjectID, const CMIOObjectPropertyAddress *, UInt32
     * qualifierDataSize, const void *qualifierData, UInt32 dataSize, const void *data)}.
     */
    private static final MethodHandle SET_DATA = Native.function(LIBRARY, "CMIOObjectSetPropertyData",
            FunctionDescriptor.of(JAVA_INT, JAVA_INT, ADDRESS, JAVA_INT, ADDRESS, JAVA_INT, ADDRESS));

    /**
     * {@code OSStatus CMIOObjectIsPropertySettable(CMIOObjectID, const CMIOObjectPropertyAddress *, Boolean
     * *isSettable)}.
     */
    private static final MethodHandle IS_SETTABLE = Native.function(LIBRARY, "CMIOObjectIsPropertySettable",
            FunctionDescriptor.of(JAVA_INT, JAVA_INT, ADDRESS, ADDRESS));

    /**
     * {@code OSStatus CMIOStreamCopyBufferQueue(CMIOStreamID, CMIODeviceStreamQueueAlteredProc, void *refCon,
     * CMSimpleQueueRef *queue)}.
     */
    private static final MethodHandle COPY_QUEUE = Native.function(LIBRARY, "CMIOStreamCopyBufferQueue",
            FunctionDescriptor.of(JAVA_INT, JAVA_INT, ADDRESS, ADDRESS, ADDRESS));

    /**
     * {@code OSStatus CMIODeviceStartStream(CMIODeviceID, CMIOStreamID)}.
     */
    private static final MethodHandle START = Native.function(LIBRARY, "CMIODeviceStartStream",
            FunctionDescriptor.of(JAVA_INT, JAVA_INT, JAVA_INT));

    /**
     * {@code OSStatus CMIODeviceStopStream(CMIODeviceID, CMIOStreamID)}.
     */
    private static final MethodHandle STOP = Native.function(LIBRARY, "CMIODeviceStopStream",
            FunctionDescriptor.of(JAVA_INT, JAVA_INT, JAVA_INT));

    /**
     * {@code OSStatus CMSimpleQueueEnqueue(CMSimpleQueueRef, const void *element)}.
     */
    private static final MethodHandle ENQUEUE = Native.function(CORE_MEDIA, "CMSimpleQueueEnqueue",
            FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS));

    /**
     * {@code int32_t CMSimpleQueueGetCount(CMSimpleQueueRef)}.
     */
    private static final MethodHandle QUEUE_COUNT = Native.function(CORE_MEDIA, "CMSimpleQueueGetCount",
            FunctionDescriptor.of(JAVA_INT, ADDRESS));

    /**
     * {@code int32_t CMSimpleQueueGetCapacity(CMSimpleQueueRef)}.
     */
    private static final MethodHandle QUEUE_CAPACITY = Native.function(CORE_MEDIA, "CMSimpleQueueGetCapacity",
            FunctionDescriptor.of(JAVA_INT, ADDRESS));

    /**
     * {@code OSStatus CMVideoFormatDescriptionCreateForImageBuffer(CFAllocatorRef, CVImageBufferRef,
     * CMVideoFormatDescriptionRef *)}.
     */
    private static final MethodHandle CREATE_FORMAT = Native.function(CORE_MEDIA,
            "CMVideoFormatDescriptionCreateForImageBuffer", FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS, ADDRESS));

    /**
     * {@code OSStatus CMSampleBufferCreateReadyWithImageBuffer(CFAllocatorRef, CVImageBufferRef,
     * CMVideoFormatDescriptionRef, const CMSampleTimingInfo *, CMSampleBufferRef *)}.
     */
    private static final MethodHandle CREATE_SAMPLE = Native.function(CORE_MEDIA,
            "CMSampleBufferCreateReadyWithImageBuffer",
            FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS, ADDRESS, ADDRESS, ADDRESS));

    /**
     * {@code CVReturn CVPixelBufferCreate(CFAllocatorRef, size_t width, size_t height, OSType, CFDictionaryRef
     * attributes, CVPixelBufferRef *)}.
     */
    private static final MethodHandle CREATE_PIXEL_BUFFER = Native.function(CORE_VIDEO, "CVPixelBufferCreate",
            FunctionDescriptor.of(JAVA_INT, ADDRESS, JAVA_LONG, JAVA_LONG, JAVA_INT, ADDRESS, ADDRESS));

    /**
     * {@code CVReturn CVPixelBufferLockBaseAddress(CVPixelBufferRef, CVPixelBufferLockFlags)}.
     */
    private static final MethodHandle LOCK = Native.function(CORE_VIDEO, "CVPixelBufferLockBaseAddress",
            FunctionDescriptor.of(JAVA_INT, ADDRESS, JAVA_LONG));

    /**
     * {@code CVReturn CVPixelBufferUnlockBaseAddress(CVPixelBufferRef, CVPixelBufferLockFlags)}.
     */
    private static final MethodHandle UNLOCK = Native.function(CORE_VIDEO, "CVPixelBufferUnlockBaseAddress",
            FunctionDescriptor.of(JAVA_INT, ADDRESS, JAVA_LONG));

    /**
     * {@code kCVPixelBufferIOSurfacePropertiesKey}: an IOSurface-backed buffer, which crosses processes.
     */
    private static final MemorySegment IOSURFACE_PROPERTIES_KEY = Frameworks.requiredConstant(CORE_VIDEO,
            "kCVPixelBufferIOSurfacePropertiesKey");

    /**
     * {@code CFDictionaryRef CFDictionaryCreate(CFAllocatorRef, const void **keys, const void **values, CFIndex,
     * const CFDictionaryKeyCallBacks *, const CFDictionaryValueCallBacks *)}.
     */
    private static final MethodHandle CREATE_DICTIONARY = Native.function(CORE_FOUNDATION, "CFDictionaryCreate",
            FunctionDescriptor.of(ADDRESS, ADDRESS, ADDRESS, ADDRESS, JAVA_LONG, ADDRESS, ADDRESS));

    /**
     * {@code kCFTypeDictionaryKeyCallBacks}, the structure itself.
     */
    private static final MemorySegment KEY_CALLBACKS = Frameworks.symbol(CORE_FOUNDATION, "kCFTypeDictionaryKeyCallBacks");

    /**
     * {@code kCFTypeDictionaryValueCallBacks}, the structure itself.
     */
    private static final MemorySegment VALUE_CALLBACKS = Frameworks.symbol(CORE_FOUNDATION,
            "kCFTypeDictionaryValueCallBacks");

    /**
     * The {@code CMIODeviceStreamQueueAlteredProc} passed to {@link #copyQueue}: it does nothing, since the
     * producer checks the queue's fill before each enqueue.
     */
    private static final MemorySegment QUEUE_ALTERED = queueAlteredStub();

    /**
     * {@code kCVReturnSuccess} and {@code noErr}.
     */
    static final int SUCCESS = 0;

    /**
     * Prevents instantiation.
     */
    private CoreMediaIo() {
        throw new AssertionError();
    }

    /**
     * Builds the failure of a call on a virtual camera.
     *
     * @param operation the name of the failed call
     * @param status the {@code OSStatus} or {@code CVReturn}
     * @param camera the virtual camera, as named in the message
     * @return the failure
     */
    static CaptureException failure(String operation, int status, String camera) {
        return new CaptureException.DeviceFailure(operation, status, operation + " failed for " + camera
                + " (status " + status + ")");
    }

    /**
     * Writes a property address.
     *
     * @param arena the allocator
     * @param selector the property
     * @return the address, global scope, main element
     */
    private static MemorySegment address(Arena arena, int selector) {
        var address = arena.allocate(PROPERTY_ADDRESS);
        address.set(JAVA_INT, 0, selector);
        address.set(JAVA_INT, 4, SCOPE_GLOBAL);
        address.set(JAVA_INT, 8, ELEMENT_MAIN);
        return address;
    }

    /**
     * Reads a property that is an array of object identifiers.
     *
     * @param object the Core Media I/O object identifier
     * @param selector the property
     * @return the identifiers; empty when the object has none or the property cannot be read
     */
    static int[] objectIds(int object, int selector) {
        try (var arena = Arena.ofConfined()) {
            var address = address(arena, selector);
            var size = arena.allocate(JAVA_INT);
            if ((int) GET_SIZE.invokeExact(object, address, 0, MemorySegment.NULL, size) != SUCCESS) {
                return new int[0];
            }
            var bytes = size.get(JAVA_INT, 0);
            if (bytes <= 0) {
                return new int[0];
            }
            var data = arena.allocate(bytes);
            var used = arena.allocate(JAVA_INT);
            if ((int) GET_DATA.invokeExact(object, address, 0, MemorySegment.NULL, bytes, used, data) != SUCCESS) {
                return new int[0];
            }
            var count = Math.min(bytes, used.get(JAVA_INT, 0)) / Integer.BYTES;
            var ids = new int[count];
            for (var index = 0; index < count; index++) {
                ids[index] = data.getAtIndex(JAVA_INT, index);
            }
            return ids;
        } catch (Throwable failure) {
            throw Native.rethrow(failure);
        }
    }

    /**
     * Reads a property that is a 32-bit integer.
     *
     * @param object the Core Media I/O object identifier
     * @param selector the property
     * @return the value, or {@code -1} when it cannot be read
     */
    static long integer(int object, int selector) {
        try (var arena = Arena.ofConfined()) {
            var data = arena.allocate(JAVA_INT);
            var used = arena.allocate(JAVA_INT);
            var status = (int) GET_DATA.invokeExact(object, address(arena, selector), 0, MemorySegment.NULL,
                    Integer.BYTES, used, data);
            return status == SUCCESS ? Integer.toUnsignedLong(data.get(JAVA_INT, 0)) : -1;
        } catch (Throwable failure) {
            throw Native.rethrow(failure);
        }
    }

    /**
     * Reads a property that is a Core Foundation object the caller owns.
     *
     * @param object the Core Media I/O object identifier
     * @param selector the property
     * @return the object, which the caller releases, or {@code NULL} when it cannot be read
     */
    static MemorySegment copyObject(int object, int selector) {
        try (var arena = Arena.ofConfined()) {
            var data = arena.allocate(ADDRESS);
            var used = arena.allocate(JAVA_INT);
            var status = (int) GET_DATA.invokeExact(object, address(arena, selector), 0, MemorySegment.NULL,
                    (int) ADDRESS.byteSize(), used, data);
            return status == SUCCESS ? data.get(ADDRESS, 0) : MemorySegment.NULL;
        } catch (Throwable failure) {
            throw Native.rethrow(failure);
        }
    }

    /**
     * Reads a property that is a string.
     *
     * @param object the Core Media I/O object identifier
     * @param selector the property
     * @return the string, or {@code null} when it cannot be read
     */
    static String string(int object, int selector) {
        var string = copyObject(object, selector);
        if (ObjC.isNull(string)) {
            return null;
        }
        try {
            return CoreFoundation.string(string);
        } finally {
            CoreFoundation.release(string);
        }
    }

    /**
     * Sets a property that is a Core Foundation object, when the object lets it be set.
     *
     * @param object the Core Media I/O object identifier
     * @param selector the property
     * @param value the new value
     * @return whether the property was set
     */
    static boolean setObject(int object, int selector, MemorySegment value) {
        try (var arena = Arena.ofConfined()) {
            var address = address(arena, selector);
            var settable = arena.allocate(JAVA_BYTE);
            if ((int) IS_SETTABLE.invokeExact(object, address, settable) != SUCCESS || settable.get(JAVA_BYTE, 0) == 0) {
                return false;
            }
            var data = arena.allocate(ADDRESS);
            data.set(ADDRESS, 0, value);
            return (int) SET_DATA.invokeExact(object, address, 0, MemorySegment.NULL, (int) ADDRESS.byteSize(), data)
                    == SUCCESS;
        } catch (Throwable failure) {
            throw Native.rethrow(failure);
        }
    }

    /**
     * Copies the buffer queue of a sink stream.
     *
     * @param stream the sink stream identifier
     * @param queue receives the {@code CMSimpleQueueRef}, which the caller releases
     * @return the status
     */
    static int copyQueue(int stream, MemorySegment queue) {
        try {
            return (int) COPY_QUEUE.invokeExact(stream, QUEUE_ALTERED, MemorySegment.NULL, queue);
        } catch (Throwable failure) {
            throw Native.rethrow(failure);
        }
    }

    /**
     * Starts a device's stream.
     *
     * @param device the device identifier
     * @param stream the stream identifier
     * @return the status
     */
    static int start(int device, int stream) {
        try {
            return (int) START.invokeExact(device, stream);
        } catch (Throwable failure) {
            throw Native.rethrow(failure);
        }
    }

    /**
     * Stops a device's stream, ignoring failures.
     *
     * @param device the device identifier
     * @param stream the stream identifier
     */
    static void stop(int device, int stream) {
        try {
            var ignored = (int) STOP.invokeExact(device, stream);
        } catch (Throwable failure) {
            throw Native.rethrow(failure);
        }
    }

    /**
     * Returns whether a queue has room for another element.
     *
     * @param queue the {@code CMSimpleQueueRef}
     * @return whether its count is below its capacity
     */
    static boolean hasRoom(MemorySegment queue) {
        try {
            return (int) QUEUE_COUNT.invokeExact(queue) < (int) QUEUE_CAPACITY.invokeExact(queue);
        } catch (Throwable failure) {
            throw Native.rethrow(failure);
        }
    }

    /**
     * Enqueues an element.
     *
     * @param queue the {@code CMSimpleQueueRef}
     * @param element the element, whose reference passes to the queue's consumer on success
     * @return the status
     */
    static int enqueue(MemorySegment queue, MemorySegment element) {
        try {
            return (int) ENQUEUE.invokeExact(queue, element);
        } catch (Throwable failure) {
            throw Native.rethrow(failure);
        }
    }

    /**
     * Creates the attributes of an IOSurface-backed pixel buffer.
     *
     * @return the dictionary, which the caller releases
     */
    static MemorySegment ioSurfaceAttributes() {
        try (var arena = Arena.ofConfined()) {
            var empty = (MemorySegment) CREATE_DICTIONARY.invokeExact(MemorySegment.NULL, MemorySegment.NULL,
                    MemorySegment.NULL, 0L, KEY_CALLBACKS, VALUE_CALLBACKS);
            try {
                var keys = arena.allocate(ADDRESS);
                keys.set(ADDRESS, 0, IOSURFACE_PROPERTIES_KEY);
                var values = arena.allocate(ADDRESS);
                values.set(ADDRESS, 0, empty);
                return (MemorySegment) CREATE_DICTIONARY.invokeExact(MemorySegment.NULL, keys, values, 1L,
                        KEY_CALLBACKS, VALUE_CALLBACKS);
            } finally {
                CoreFoundation.release(empty);
            }
        } catch (Throwable failure) {
            throw Native.rethrow(failure);
        }
    }

    /**
     * Creates a pixel buffer.
     *
     * @param width the width in pixels
     * @param height the height in pixels
     * @param pixelFormat the Core Video pixel format
     * @param attributes the pixel buffer attributes dictionary, or {@code NULL}
     * @param buffer receives the {@code CVPixelBufferRef}, which the caller releases
     * @return the {@code CVReturn}
     */
    static int createPixelBuffer(int width, int height, int pixelFormat, MemorySegment attributes, MemorySegment buffer) {
        try {
            return (int) CREATE_PIXEL_BUFFER.invokeExact(MemorySegment.NULL, (long) width, (long) height, pixelFormat,
                    attributes, buffer);
        } catch (Throwable failure) {
            throw Native.rethrow(failure);
        }
    }

    /**
     * Locks a pixel buffer's memory for writing.
     *
     * @param pixelBuffer the pixel buffer
     * @return whether the lock succeeded
     */
    static boolean lockForWriting(MemorySegment pixelBuffer) {
        try {
            return (int) LOCK.invokeExact(pixelBuffer, 0L) == SUCCESS;
        } catch (Throwable failure) {
            throw Native.rethrow(failure);
        }
    }

    /**
     * Unlocks a pixel buffer locked by {@link #lockForWriting(MemorySegment)}.
     *
     * @param pixelBuffer the pixel buffer
     */
    static void unlockForWriting(MemorySegment pixelBuffer) {
        try {
            var ignored = (int) UNLOCK.invokeExact(pixelBuffer, 0L);
        } catch (Throwable failure) {
            throw Native.rethrow(failure);
        }
    }

    /**
     * Creates the format description of a pixel buffer.
     *
     * @param pixelBuffer the pixel buffer
     * @param description receives the {@code CMVideoFormatDescriptionRef}, which the caller releases
     * @return the status
     */
    static int createFormat(MemorySegment pixelBuffer, MemorySegment description) {
        try {
            return (int) CREATE_FORMAT.invokeExact(MemorySegment.NULL, pixelBuffer, description);
        } catch (Throwable failure) {
            throw Native.rethrow(failure);
        }
    }

    /**
     * Creates a ready sample buffer around a pixel buffer.
     *
     * @param pixelBuffer the pixel buffer
     * @param description its format description
     * @param timing the {@link CmTime#SAMPLE_TIMING}
     * @param sample receives the {@code CMSampleBufferRef}, which the caller releases
     * @return the status
     */
    static int createSample(MemorySegment pixelBuffer, MemorySegment description, MemorySegment timing,
                            MemorySegment sample) {
        try {
            return (int) CREATE_SAMPLE.invokeExact(MemorySegment.NULL, pixelBuffer, description, timing, sample);
        } catch (Throwable failure) {
            throw Native.rethrow(failure);
        }
    }

    /**
     * Builds the queue-altered callback.
     *
     * @return the upcall stub, alive as long as the process
     */
    private static MemorySegment queueAlteredStub() {
        try {
            var handle = MethodHandles.lookup().findStatic(CoreMediaIo.class, "onQueueAltered",
                    MethodType.methodType(void.class, int.class, MemorySegment.class, MemorySegment.class));
            return Native.LINKER.upcallStub(handle, FunctionDescriptor.ofVoid(JAVA_INT, ADDRESS, ADDRESS), Arena.global());
        } catch (ReflectiveOperationException exception) {
            throw new AssertionError(exception);
        }
    }

    /**
     * Receives a {@code CMIODeviceStreamQueueAlteredProc} call; the producer has nothing to do then.
     *
     * @param stream the stream identifier
     * @param token the element dequeued
     * @param refCon the reference constant, {@code NULL}
     */
    private static void onQueueAltered(int stream, MemorySegment token, MemorySegment refCon) {
        // The producer checks the queue's fill before each enqueue, so a dequeue needs no action.
    }
}
