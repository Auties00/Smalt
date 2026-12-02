package com.github.auties00.smalt.capture.internal.macos;

import com.github.auties00.smalt.capture.internal.Native;

import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.SegmentAllocator;
import java.lang.foreign.SymbolLookup;
import java.lang.invoke.MethodHandle;
import java.util.ArrayList;
import java.util.List;

import static java.lang.foreign.ValueLayout.ADDRESS;
import static java.lang.foreign.ValueLayout.JAVA_BYTE;
import static java.lang.foreign.ValueLayout.JAVA_INT;
import static java.lang.foreign.ValueLayout.JAVA_LONG;

/**
 * Calls CoreMedia: sample buffers, format descriptions and the host clock.
 *
 * <p>This class loads the framework when it is initialized, which only happens on macOS.
 */
@SuppressWarnings("restricted")
final class CoreMedia {
    /**
     * The framework.
     */
    private static final SymbolLookup LIBRARY = Frameworks.load(Frameworks.CORE_MEDIA);

    /**
     * {@code CVImageBufferRef CMSampleBufferGetImageBuffer(CMSampleBufferRef sbuf)}.
     */
    private static final MethodHandle IMAGE_BUFFER = Native.function(LIBRARY, "CMSampleBufferGetImageBuffer",
            FunctionDescriptor.of(ADDRESS, ADDRESS));

    /**
     * {@code CMTime CMSampleBufferGetPresentationTimeStamp(CMSampleBufferRef sbuf)}.
     */
    private static final MethodHandle PRESENTATION_TIME = Native.function(LIBRARY, "CMSampleBufferGetPresentationTimeStamp",
            FunctionDescriptor.of(CmTime.LAYOUT, ADDRESS));

    /**
     * {@code CFArrayRef CMSampleBufferGetSampleAttachmentsArray(CMSampleBufferRef sbuf,
     * Boolean createIfNecessary)}.
     */
    private static final MethodHandle SAMPLE_ATTACHMENTS = Native.function(LIBRARY, "CMSampleBufferGetSampleAttachmentsArray",
            FunctionDescriptor.of(ADDRESS, ADDRESS, JAVA_BYTE));

    /**
     * {@code CMVideoDimensions CMVideoFormatDescriptionGetDimensions(
     * CMVideoFormatDescriptionRef videoDesc)}.
     */
    private static final MethodHandle DIMENSIONS = Native.function(LIBRARY, "CMVideoFormatDescriptionGetDimensions",
            FunctionDescriptor.of(NativeLayouts.CM_VIDEO_DIMENSIONS, ADDRESS));

    /**
     * {@code FourCharCode CMFormatDescriptionGetMediaSubType(CMFormatDescriptionRef desc)}.
     */
    private static final MethodHandle MEDIA_SUBTYPE = Native.function(LIBRARY, "CMFormatDescriptionGetMediaSubType",
            FunctionDescriptor.of(JAVA_INT, ADDRESS));

    /**
     * The largest number of parameter sets read from a format description.
     */
    private static final long MAX_PARAMETER_SETS = 64;

    /**
     * The largest parameter set read from a format description.
     */
    private static final long MAX_PARAMETER_SET_BYTES = 1 << 16;

    /**
     * {@code CMBlockBufferRef CMSampleBufferGetDataBuffer(CMSampleBufferRef sbuf)}.
     */
    private static final MethodHandle DATA_BUFFER = Native.function(LIBRARY, "CMSampleBufferGetDataBuffer",
            FunctionDescriptor.of(ADDRESS, ADDRESS));

    /**
     * {@code CMFormatDescriptionRef CMSampleBufferGetFormatDescription(CMSampleBufferRef sbuf)}.
     */
    private static final MethodHandle FORMAT_DESCRIPTION = Native.function(LIBRARY, "CMSampleBufferGetFormatDescription",
            FunctionDescriptor.of(ADDRESS, ADDRESS));

    /**
     * {@code OSStatus CMSampleBufferGetAudioBufferListWithRetainedBlockBuffer(CMSampleBufferRef, size_t
     * *bufferListSizeNeededOut, AudioBufferList *bufferListOut, size_t bufferListSize, CFAllocatorRef,
     * CFAllocatorRef, uint32_t flags, CMBlockBufferRef *blockBufferOut)}.
     */
    private static final MethodHandle AUDIO_BUFFER_LIST = Native.function(LIBRARY,
            "CMSampleBufferGetAudioBufferListWithRetainedBlockBuffer",
            FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS, ADDRESS, JAVA_LONG, ADDRESS, ADDRESS, JAVA_INT, ADDRESS));

    /**
     * {@code kCMSampleBufferFlag_AudioBufferList_Assure16ByteAlignment}.
     */
    private static final int AUDIO_BUFFER_LIST_ALIGNED = 1;

    /**
     * {@code size_t CMBlockBufferGetDataLength(CMBlockBufferRef theBuffer)}.
     */
    private static final MethodHandle DATA_LENGTH = Native.function(LIBRARY, "CMBlockBufferGetDataLength",
            FunctionDescriptor.of(JAVA_LONG, ADDRESS));

    /**
     * {@code OSStatus CMBlockBufferCopyDataBytes(CMBlockBufferRef, size_t offsetToData, size_t dataLength,
     * void *destination)}.
     */
    private static final MethodHandle COPY_DATA = Native.function(LIBRARY, "CMBlockBufferCopyDataBytes",
            FunctionDescriptor.of(JAVA_INT, ADDRESS, JAVA_LONG, JAVA_LONG, ADDRESS));

    /**
     * {@code OSStatus CMVideoFormatDescriptionGetH264ParameterSetAtIndex(CMFormatDescriptionRef, size_t index,
     * const uint8_t **pointer, size_t *size, size_t *count, int *nalUnitHeaderLength)}.
     */
    private static final MethodHandle H264_PARAMETER_SET = Native.function(LIBRARY,
            "CMVideoFormatDescriptionGetH264ParameterSetAtIndex",
            FunctionDescriptor.of(JAVA_INT, ADDRESS, JAVA_LONG, ADDRESS, ADDRESS, ADDRESS, ADDRESS));

    /**
     * {@code OSStatus CMVideoFormatDescriptionGetHEVCParameterSetAtIndex(CMFormatDescriptionRef, size_t index,
     * const uint8_t **pointer, size_t *size, size_t *count, int *nalUnitHeaderLength)}.
     */
    private static final MethodHandle HEVC_PARAMETER_SET = Native.function(LIBRARY,
            "CMVideoFormatDescriptionGetHEVCParameterSetAtIndex",
            FunctionDescriptor.of(JAVA_INT, ADDRESS, JAVA_LONG, ADDRESS, ADDRESS, ADDRESS, ADDRESS));

    /**
     * {@code CMClockRef CMClockGetHostTimeClock(void)}.
     */
    private static final MethodHandle HOST_CLOCK = Native.function(LIBRARY, "CMClockGetHostTimeClock",
            FunctionDescriptor.of(ADDRESS));

    /**
     * {@code CMTime CMClockGetTime(CMClockRef clock)}.
     */
    private static final MethodHandle CLOCK_TIME = Native.function(LIBRARY, "CMClockGetTime",
            FunctionDescriptor.of(CmTime.LAYOUT, ADDRESS));

    /**
     * Prevents instantiation.
     */
    private CoreMedia() {
        throw new AssertionError();
    }

    /**
     * Returns the image of a video sample buffer.
     *
     * @param sampleBuffer the sample buffer
     * @return the {@code CVImageBufferRef}, not retained, or {@code NULL} when the buffer carries
     * no image
     */
    static MemorySegment imageBuffer(MemorySegment sampleBuffer) {
        try {
            return (MemorySegment) IMAGE_BUFFER.invokeExact(sampleBuffer);
        } catch (Throwable failure) {
            throw Native.rethrow(failure);
        }
    }

    /**
     * Returns the presentation time of a sample buffer.
     *
     * @param sampleBuffer the sample buffer
     * @return the time, possibly not numeric
     */
    static CmTime presentationTime(MemorySegment sampleBuffer) {
        try (var arena = Arena.ofConfined()) {
            var time = (MemorySegment) PRESENTATION_TIME.invokeExact((SegmentAllocator) arena, sampleBuffer);
            return CmTime.read(time);
        } catch (Throwable failure) {
            throw Native.rethrow(failure);
        }
    }

    /**
     * Returns the per-sample attachment dictionaries of a sample buffer.
     *
     * @param sampleBuffer the sample buffer
     * @return the {@code CFArrayRef}, not retained, or {@code NULL} when it has none
     */
    static MemorySegment sampleAttachments(MemorySegment sampleBuffer) {
        try {
            return (MemorySegment) SAMPLE_ATTACHMENTS.invokeExact(sampleBuffer, (byte) 0);
        } catch (Throwable failure) {
            throw Native.rethrow(failure);
        }
    }

    /**
     * Returns the dimensions of a video format description.
     *
     * @param description the format description
     * @return the width and height in pixels
     */
    static int[] dimensions(MemorySegment description) {
        try (var arena = Arena.ofConfined()) {
            var dimensions = (MemorySegment) DIMENSIONS.invokeExact((SegmentAllocator) arena, description);
            return new int[]{dimensions.get(JAVA_INT, 0), dimensions.get(JAVA_INT, 4)};
        } catch (Throwable failure) {
            throw Native.rethrow(failure);
        }
    }

    /**
     * Returns the media subtype of a format description.
     *
     * @param description the format description
     * @return the subtype, a four-character code such as {@code '420v'}
     */
    static int mediaSubtype(MemorySegment description) {
        try {
            return (int) MEDIA_SUBTYPE.invokeExact(description);
        } catch (Throwable failure) {
            throw Native.rethrow(failure);
        }
    }

    /**
     * Copies the bytes of a sample buffer that carries compressed data.
     *
     * @param sampleBuffer the {@code CMSampleBufferRef}
     * @param limit the largest number of bytes accepted
     * @return the bytes, or {@code null} when the buffer has no data block, is empty or exceeds the limit
     */
    static byte[] data(MemorySegment sampleBuffer, long limit) {
        try (var arena = Arena.ofConfined()) {
            var block = (MemorySegment) DATA_BUFFER.invokeExact(sampleBuffer);
            if (block.equals(MemorySegment.NULL)) {
                return null;
            }
            var length = (long) DATA_LENGTH.invokeExact(block);
            if (length <= 0 || length > limit) {
                return null;
            }
            var bytes = arena.allocate(length);
            if ((int) COPY_DATA.invokeExact(block, 0L, length, bytes) != 0) {
                return null;
            }
            return bytes.toArray(JAVA_BYTE);
        } catch (Throwable failure) {
            throw Native.rethrow(failure);
        }
    }

    /**
     * Fills an {@code AudioBufferList} with the buffers of an audio sample buffer.
     *
     * @param sampleBuffer the {@code CMSampleBufferRef}
     * @param list the memory receiving the list
     * @param block the slot receiving the retained {@code CMBlockBufferRef} that owns the samples, which the
     * caller releases with {@link CoreFoundation#release(MemorySegment)} once it has read them
     * @return whether the list was filled; {@code false} when the buffer holds no audio or more buffers
     * than {@code list} holds
     */
    static boolean audioBufferList(MemorySegment sampleBuffer, MemorySegment list, MemorySegment block) {
        try {
            block.set(ADDRESS, 0, MemorySegment.NULL);
            return (int) AUDIO_BUFFER_LIST.invokeExact(sampleBuffer, MemorySegment.NULL, list, list.byteSize(),
                    MemorySegment.NULL, MemorySegment.NULL, AUDIO_BUFFER_LIST_ALIGNED, block) == 0;
        } catch (Throwable failure) {
            throw Native.rethrow(failure);
        }
    }

    /**
     * Returns the format description of a sample buffer.
     *
     * @param sampleBuffer the {@code CMSampleBufferRef}
     * @return the {@code CMFormatDescriptionRef}, borrowed, or {@link MemorySegment#NULL}
     */
    static MemorySegment formatDescription(MemorySegment sampleBuffer) {
        try {
            return (MemorySegment) FORMAT_DESCRIPTION.invokeExact(sampleBuffer);
        } catch (Throwable failure) {
            throw Native.rethrow(failure);
        }
    }

    /**
     * Reads the parameter sets and the NAL unit length size of an H.264 or HEVC format description.
     *
     * @param description the {@code CMVideoFormatDescriptionRef}
     * @param hevc whether the description is HEVC rather than H.264
     * @return the parameter sets in their order and the length size, or {@code null} when the description
     * holds none
     */
    static ParameterSets parameterSets(MemorySegment description, boolean hevc) {
        var function = hevc ? HEVC_PARAMETER_SET : H264_PARAMETER_SET;
        try (var arena = Arena.ofConfined()) {
            var pointer = arena.allocate(ADDRESS);
            var size = arena.allocate(JAVA_LONG);
            var count = arena.allocate(JAVA_LONG);
            var lengthSize = arena.allocate(JAVA_INT);
            if ((int) function.invokeExact(description, 0L, pointer, size, count, lengthSize) != 0) {
                return null;
            }
            var total = count.get(JAVA_LONG, 0);
            if (total <= 0 || total > MAX_PARAMETER_SETS) {
                return null;
            }
            var sets = new ArrayList<byte[]>();
            for (var index = 0L; index < total; index++) {
                if ((int) function.invokeExact(description, index, pointer, size, MemorySegment.NULL, MemorySegment.NULL) != 0) {
                    return null;
                }
                var length = size.get(JAVA_LONG, 0);
                if (length <= 0 || length > MAX_PARAMETER_SET_BYTES) {
                    return null;
                }
                sets.add(pointer.get(ADDRESS, 0).reinterpret(length).toArray(JAVA_BYTE));
            }
            return new ParameterSets(List.copyOf(sets), lengthSize.get(JAVA_INT, 0));
        } catch (Throwable failure) {
            throw Native.rethrow(failure);
        }
    }

    /**
     * The parameter sets of an H.264 or HEVC stream.
     *
     * @param sets the parameter set NAL units, in their order
     * @param lengthSize the bytes of the length prefix of each NAL unit of the samples
     */
    record ParameterSets(List<byte[]> sets, int lengthSize) {
    }

    /**
     * Returns the current time of the host clock, the clock capture timestamps are expressed in.
     *
     * @return the time
     */
    static CmTime hostTime() {
        try (var arena = Arena.ofConfined()) {
            var clock = (MemorySegment) HOST_CLOCK.invokeExact();
            var time = (MemorySegment) CLOCK_TIME.invokeExact((SegmentAllocator) arena, clock);
            return CmTime.read(time);
        } catch (Throwable failure) {
            throw Native.rethrow(failure);
        }
    }
}
