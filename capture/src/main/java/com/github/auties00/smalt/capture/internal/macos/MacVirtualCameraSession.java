package com.github.auties00.smalt.capture.internal.macos;

import com.github.auties00.smalt.capture.VirtualCamera;
import com.github.auties00.smalt.capture.VirtualCameraSession;
import com.github.auties00.smalt.capture.exception.CaptureException;
import com.github.auties00.smalt.capture.internal.VirtualFrames;
import com.github.auties00.smalt.image.YuvPicture;
import com.github.auties00.smalt.track.Rational;

import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.util.concurrent.locks.ReentrantLock;

import static java.lang.foreign.MemoryLayout.PathElement.groupElement;
import static java.lang.foreign.ValueLayout.ADDRESS;

/**
 * Feeds the sink stream of a Core Media I/O camera extension.
 *
 * <p>Every {@link #write(YuvPicture)} fills a new IOSurface-backed {@code CVPixelBuffer} of the sink's pixel
 * format (IOSurface backing is what lets the buffer cross into the extension's process), wraps it in a ready
 * {@code CMSampleBuffer} stamped with the host clock and lasting one frame, and enqueues it on the stream's
 * buffer queue, whose consumer releases it. A picture written while the queue is full is dropped, as the
 * extension has not yet taken the ones before it. A {@code BGRA} sink gets the pictures converted to R'G'B'.
 */
final class MacVirtualCameraSession implements VirtualCameraSession {
    /**
     * The offset of {@code CMSampleTimingInfo.duration}.
     */
    private static final long TIMING_DURATION = CmTime.SAMPLE_TIMING.byteOffset(groupElement("duration"));

    /**
     * The offset of {@code CMSampleTimingInfo.presentationTimeStamp}.
     */
    private static final long TIMING_PRESENTATION = CmTime.SAMPLE_TIMING.byteOffset(
            groupElement("presentationTimeStamp"));

    /**
     * The device.
     */
    private final VirtualCamera camera;

    /**
     * The {@code CMIODeviceID}.
     */
    private final int device;

    /**
     * The sink's {@code CMIOStreamID}.
     */
    private final int stream;

    /**
     * The stream's {@code CMSimpleQueueRef}, released by {@link #close()}.
     */
    private final MemorySegment queue;

    /**
     * The sink's Core Video pixel format.
     */
    private final int pixelFormat;

    /**
     * The picture width.
     */
    private final int width;

    /**
     * The picture height.
     */
    private final int height;

    /**
     * The frame rate stamped on the samples.
     */
    private final Rational frameRate;

    /**
     * The duration of one sample.
     */
    private final CmTime frameDuration;

    /**
     * The attributes of the pixel buffers, released by {@link #close()}.
     */
    private final MemorySegment attributes;

    /**
     * Serializes writes with {@link #close()}.
     */
    private final ReentrantLock lock;

    /**
     * Whether {@link #close()} ran, guarded by {@link #lock}.
     */
    private boolean closed;

    /**
     * Wraps a started sink stream.
     *
     * @param camera the device
     * @param device the {@code CMIODeviceID}
     * @param stream the sink's {@code CMIOStreamID}
     * @param queue the stream's buffer queue, owned by the session
     * @param pixelFormat the sink's pixel format, one of {@link MacVirtualCameras.SinkFormat#FILLED}
     * @param width the picture width
     * @param height the picture height
     * @param frameRate the frame rate
     */
    MacVirtualCameraSession(VirtualCamera camera, int device, int stream, MemorySegment queue, int pixelFormat,
                            int width, int height, Rational frameRate) {
        this.camera = camera;
        this.device = device;
        this.stream = stream;
        this.queue = queue;
        this.pixelFormat = pixelFormat;
        this.width = width;
        this.height = height;
        this.frameRate = frameRate;
        this.frameDuration = CmTime.frameDuration(frameRate);
        this.attributes = CoreMediaIo.ioSurfaceAttributes();
        this.lock = new ReentrantLock();
    }

    @Override
    public VirtualCamera device() {
        return camera;
    }

    @Override
    public int width() {
        return width;
    }

    @Override
    public int height() {
        return height;
    }

    @Override
    public Rational frameRate() {
        return frameRate;
    }

    @Override
    public void write(YuvPicture picture) throws CaptureException {
        VirtualFrames.check(picture, width, height);
        lock.lock();
        try (var arena = Arena.ofConfined()) {
            if (closed) {
                throw new IllegalStateException("the virtual camera session is closed");
            }
            if (!CoreMediaIo.hasRoom(queue)) {
                return;
            }
            var out = arena.allocate(ADDRESS);
            var status = CoreMediaIo.createPixelBuffer(width, height, pixelFormat, attributes, out);
            if (status != CoreMediaIo.SUCCESS) {
                throw CoreMediaIo.failure("CVPixelBufferCreate", status, camera.name());
            }
            var pixelBuffer = out.get(ADDRESS, 0);
            try {
                fill(pixelBuffer, picture);
                enqueue(arena, pixelBuffer);
            } finally {
                CoreFoundation.release(pixelBuffer);
            }
        } finally {
            lock.unlock();
        }
    }

    /**
     * Copies a picture into a pixel buffer of the sink's format.
     *
     * @param pixelBuffer the pixel buffer
     * @param picture the picture, checked
     * @throws CaptureException.DeviceFailure if the buffer cannot be locked or has no memory
     */
    private void fill(MemorySegment pixelBuffer, YuvPicture picture) throws CaptureException.DeviceFailure {
        if (!CoreMediaIo.lockForWriting(pixelBuffer)) {
            throw new CaptureException.DeviceFailure("CVPixelBufferLockBaseAddress", "CVPixelBufferLockBaseAddress failed");
        }
        try {
            if (pixelFormat == FourCc.PLANAR_420) {
                var luma = writable(CoreVideo.plane(pixelBuffer, 0));
                var cb = writable(CoreVideo.plane(pixelBuffer, 1));
                var cr = writable(CoreVideo.plane(pixelBuffer, 2));
                if (cb.stride() != cr.stride()) {
                    throw new CaptureException.DeviceFailure("CVPixelBufferCreate",
                            "the Cb and Cr planes of a y420 buffer have different strides");
                }
                VirtualFrames.planar(picture, luma.memory(), luma.stride(), cb.memory(), cr.memory(), cb.stride());
            } else if (pixelFormat == FourCc.NV12_VIDEO_RANGE || pixelFormat == FourCc.NV12_FULL_RANGE) {
                var luma = writable(CoreVideo.plane(pixelBuffer, 0));
                var chroma = writable(CoreVideo.plane(pixelBuffer, 1));
                VirtualFrames.semiPlanar(picture, luma.memory(), luma.stride(), chroma.memory(), chroma.stride());
            } else if (pixelFormat == FourCc.BGRA) {
                var packed = writable(CoreVideo.packed(pixelBuffer));
                VirtualFrames.bgra(picture, packed.memory(), packed.stride());
            } else {
                var packed = writable(CoreVideo.packed(pixelBuffer));
                VirtualFrames.packed(picture, packed.memory(), packed.stride(), pixelFormat == FourCc.UYVY);
            }
        } finally {
            CoreMediaIo.unlockForWriting(pixelBuffer);
        }
    }

    /**
     * Wraps a filled pixel buffer in a sample buffer and enqueues it.
     *
     * @param arena the allocator of the call
     * @param pixelBuffer the pixel buffer
     * @throws CaptureException if the sample buffer cannot be made or enqueued
     */
    private void enqueue(Arena arena, MemorySegment pixelBuffer) throws CaptureException {
        var descriptionOut = arena.allocate(ADDRESS);
        var status = CoreMediaIo.createFormat(pixelBuffer, descriptionOut);
        if (status != CoreMediaIo.SUCCESS) {
            throw CoreMediaIo.failure("CMVideoFormatDescriptionCreateForImageBuffer", status, camera.name());
        }
        var description = descriptionOut.get(ADDRESS, 0);
        try {
            var timing = arena.allocate(CmTime.SAMPLE_TIMING);
            frameDuration.write(timing.asSlice(TIMING_DURATION, CmTime.LAYOUT.byteSize()));
            CoreMedia.hostTime().write(timing.asSlice(TIMING_PRESENTATION, CmTime.LAYOUT.byteSize()));
            var sampleOut = arena.allocate(ADDRESS);
            status = CoreMediaIo.createSample(pixelBuffer, description, timing, sampleOut);
            if (status != CoreMediaIo.SUCCESS) {
                throw CoreMediaIo.failure("CMSampleBufferCreateReadyWithImageBuffer", status, camera.name());
            }
            var sample = sampleOut.get(ADDRESS, 0);
            status = CoreMediaIo.enqueue(queue, sample);
            if (status != CoreMediaIo.SUCCESS) {
                CoreFoundation.release(sample);
                throw CoreMediaIo.failure("CMSimpleQueueEnqueue", status, camera.name());
            }
        } finally {
            CoreFoundation.release(description);
        }
    }

    /**
     * Checks that a plane of a new pixel buffer can be written.
     *
     * @param plane the plane to check
     * @return the plane
     * @throws CaptureException.DeviceFailure if it has no memory
     */
    private static CoreVideo.Plane writable(CoreVideo.Plane plane) throws CaptureException.DeviceFailure {
        if (!plane.readable()) {
            throw new CaptureException.DeviceFailure("CVPixelBufferGetBaseAddress", "a new pixel buffer has no memory");
        }
        return plane;
    }

    @Override
    public void close() {
        lock.lock();
        try {
            if (closed) {
                return;
            }
            closed = true;
            CoreMediaIo.stop(device, stream);
            CoreFoundation.release(queue);
            CoreFoundation.release(attributes);
        } finally {
            lock.unlock();
        }
    }
}
