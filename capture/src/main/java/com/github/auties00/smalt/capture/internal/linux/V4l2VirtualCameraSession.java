package com.github.auties00.smalt.capture.internal.linux;

import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.capture.VirtualCamera;
import com.github.auties00.smalt.capture.VirtualCameraSession;
import com.github.auties00.smalt.capture.internal.VirtualFrames;
import com.github.auties00.smalt.image.YuvPicture;
import com.github.auties00.smalt.track.Rational;

import java.io.IOException;
import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.util.concurrent.locks.ReentrantLock;

import static java.lang.foreign.ValueLayout.JAVA_INT;

/**
 * Feeds a {@code v4l2loopback} node with planar 4:2:0 frames through {@code write}.
 *
 * <p>The node is set to {@code V4L2_PIX_FMT_YUV420} ({@code YU12}) on the output buffer type: a luma plane
 * of {@code bytesperline} bytes per row, then the Cb and the Cr planes of half that per row, as the
 * Video4Linux2 specification lays the format out in one buffer. Every {@link #write(YuvPicture)} writes one
 * whole frame of {@code sizeimage} bytes. The descriptor is non-blocking: a frame the driver cannot take at
 * once ({@code EAGAIN}) is dropped, as a reader slower than the producer drops frames, rather than stalling
 * the writer.
 */
final class V4l2VirtualCameraSession implements VirtualCameraSession {
    /**
     * The device.
     */
    private final VirtualCamera camera;

    /**
     * The C library, used under {@link #lock}.
     */
    private final Posix posix;

    /**
     * The node's descriptor, closed by {@link #close()}.
     */
    private final int fd;

    /**
     * The picture width.
     */
    private final int width;

    /**
     * The picture height.
     */
    private final int height;

    /**
     * The negotiated format.
     */
    private final OutputFormat format;

    /**
     * The memory of the frame being written.
     */
    private final Arena arena;

    /**
     * The frame, {@link OutputFormat#sizeImage()} bytes.
     */
    private final MemorySegment frame;

    /**
     * Serializes writes with {@link #close()}.
     */
    private final ReentrantLock lock;

    /**
     * Whether {@link #close()} ran, guarded by {@link #lock}.
     */
    private boolean closed;

    /**
     * Wraps an open node whose format is negotiated.
     *
     * @param camera the device
     * @param posix the C library
     * @param fd the descriptor, owned by the session
     * @param width the picture width
     * @param height the picture height
     * @param format the negotiated format
     */
    V4l2VirtualCameraSession(VirtualCamera camera, Posix posix, int fd, int width, int height, OutputFormat format) {
        this.camera = camera;
        this.posix = posix;
        this.fd = fd;
        this.width = width;
        this.height = height;
        this.format = format;
        this.arena = Arena.ofShared();
        this.frame = arena.allocate(format.sizeImage());
        this.lock = new ReentrantLock();
    }

    /**
     * Sets a node's output format and frame interval.
     *
     * @param device the node's requests
     * @param path the node, for messages
     * @param width the picture width, positive and even
     * @param height the picture height, positive and even
     * @param frameRate the frame rate to announce
     * @return the format the driver settled on
     * @throws MediaException.Io if the node is busy or fails
     * @throws MediaException.Unsupported if the driver changes the size or the pixel format
     */
    static OutputFormat negotiate(V4l2Device device, String path, int width, int height, Rational frameRate) {
        var pixelFormat = V4l2PixelFormat.YUV420.fourcc();
        var tight = (long) width * height * 3 / 2;
        if (tight > Integer.MAX_VALUE) {
            throw new MediaException.Unsupported.Feature("virtual camera", width + "x" + height
                    + " frames exceed the 32-bit frame size of Video4Linux2");
        }
        try (var arena = Arena.ofConfined()) {
            var format = arena.allocate(V4l2.FORMAT);
            format.set(JAVA_INT, V4l2.FORMAT_TYPE, V4l2.BUF_TYPE_VIDEO_OUTPUT);
            var pix = V4l2.FORMAT_PIX;
            format.set(JAVA_INT, pix + V4l2.PIX_WIDTH, width);
            format.set(JAVA_INT, pix + V4l2.PIX_HEIGHT, height);
            format.set(JAVA_INT, pix + V4l2.PIX_PIXELFORMAT, pixelFormat);
            format.set(JAVA_INT, pix + V4l2.PIX_FIELD, V4l2.FIELD_NONE);
            format.set(JAVA_INT, pix + V4l2.PIX_BYTESPERLINE, width);
            format.set(JAVA_INT, pix + V4l2.PIX_SIZEIMAGE, (int) tight);
            var error = device.ioctl(V4l2.VIDIOC_S_FMT, format);
            if (error == Posix.EBUSY) {
                throw ioFailure("the virtual camera " + path + " is busy: another process feeds it");
            }
            if (error != 0) {
                throw V4l2Formats.failure("VIDIOC_S_FMT", error);
            }
            var setWidth = format.get(JAVA_INT, pix + V4l2.PIX_WIDTH);
            var setHeight = format.get(JAVA_INT, pix + V4l2.PIX_HEIGHT);
            var setFormat = format.get(JAVA_INT, pix + V4l2.PIX_PIXELFORMAT);
            if (setWidth != width || setHeight != height || setFormat != pixelFormat) {
                throw new MediaException.Unsupported.Feature("virtual camera", path + " does not take " + width + "x"
                        + height + " YU12 frames (the driver offered " + setWidth + "x" + setHeight + " "
                        + V4l2.fourccName(setFormat) + ")");
            }
            var bytesPerLine = format.get(JAVA_INT, pix + V4l2.PIX_BYTESPERLINE);
            if (bytesPerLine < width) {
                bytesPerLine = width;
            }
            if ((bytesPerLine & 1) != 0) {
                throw new MediaException.Unsupported.Feature("virtual camera", path + " set an odd YU12 row pitch of "
                        + bytesPerLine + " bytes");
            }
            var needed = (long) bytesPerLine * height + (long) bytesPerLine * (height / 2);
            var sizeImage = Integer.toUnsignedLong(format.get(JAVA_INT, pix + V4l2.PIX_SIZEIMAGE));
            if (sizeImage < needed) {
                sizeImage = needed;
            }
            return new OutputFormat(bytesPerLine, sizeImage, announce(device, frameRate));
        }
    }

    /**
     * Announces a frame rate as the output's frame interval.
     *
     * @param device the node's requests
     * @param frameRate the rate
     * @return the rate the driver keeps, or {@code frameRate} when the driver does not report one (a driver
     * without {@code VIDIOC_S_PARM} on its output still takes the frames)
     */
    private static Rational announce(V4l2Device device, Rational frameRate) {
        var reduced = frameRate.reduce();
        long numerator = reduced.denominator();
        long denominator = reduced.numerator();
        if (numerator > Integer.MAX_VALUE || denominator > Integer.MAX_VALUE) {
            numerator = Math.max(1, Math.round(1_000_000.0 * reduced.denominator() / reduced.numerator()));
            denominator = 1_000_000;
        }
        try (var arena = Arena.ofConfined()) {
            var parameters = arena.allocate(V4l2.STREAMPARM);
            parameters.set(JAVA_INT, V4l2.STREAMPARM_TYPE, V4l2.BUF_TYPE_VIDEO_OUTPUT);
            parameters.set(JAVA_INT, V4l2.STREAMPARM_OUTPUT_CAPABILITY, V4l2.CAP_TIMEPERFRAME);
            parameters.set(JAVA_INT, V4l2.STREAMPARM_OUTPUT_TIMEPERFRAME, (int) numerator);
            parameters.set(JAVA_INT, V4l2.STREAMPARM_OUTPUT_TIMEPERFRAME + 4, (int) denominator);
            if (device.ioctl(V4l2.VIDIOC_S_PARM, parameters) != 0) {
                return frameRate;
            }
            var kept = Integer.toUnsignedLong(parameters.get(JAVA_INT, V4l2.STREAMPARM_OUTPUT_TIMEPERFRAME));
            var keptScale = Integer.toUnsignedLong(parameters.get(JAVA_INT, V4l2.STREAMPARM_OUTPUT_TIMEPERFRAME + 4));
            return kept > 0 && keptScale > 0 ? new Rational(keptScale, kept).reduce() : frameRate;
        }
    }

    /**
     * Lays a picture out as one {@code YU12} frame.
     *
     * @param picture the picture, checked
     * @param frame the frame memory, {@link OutputFormat#sizeImage()} bytes
     * @param format the negotiated output format, whose strides lay the planes out
     * @param height the picture height
     */
    static void pack(YuvPicture picture, MemorySegment frame, OutputFormat format, int height) {
        long lumaSize = (long) format.bytesPerLine() * height;
        long chromaStride = format.bytesPerLine() / 2;
        long chromaSize = chromaStride * (height / 2);
        VirtualFrames.planar(picture, frame.asSlice(0, lumaSize), format.bytesPerLine(),
                frame.asSlice(lumaSize, chromaSize), frame.asSlice(lumaSize + chromaSize, chromaSize), chromaStride);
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
        return format.frameRate();
    }

    @Override
    public void write(YuvPicture picture) {
        VirtualFrames.check(picture, width, height);
        lock.lock();
        try {
            if (closed) {
                throw new IllegalStateException("the virtual camera session is closed");
            }
            pack(picture, frame, format, height);
            var written = posix.write(fd, frame, frame.byteSize());
            if (written == frame.byteSize()) {
                return;
            }
            if (written >= 0) {
                throw ioFailure("the virtual camera " + camera.id() + " took " + written + " of "
                        + frame.byteSize() + " bytes of a frame");
            }
            var error = posix.errno();
            if (error == Posix.EAGAIN) {
                return;
            }
            throw error == Posix.ENODEV || error == Posix.ENXIO
                    ? ioFailure("the virtual camera " + camera.id() + " was removed")
                    : V4l2Formats.failure("write to " + camera.id(), error);
        } finally {
            lock.unlock();
        }
    }

    @Override
    public void close() {
        lock.lock();
        try {
            if (closed) {
                return;
            }
            closed = true;
            posix.close(fd);
            arena.close();
        } finally {
            lock.unlock();
        }
    }

    /**
     * Builds the failure of a device operation.
     *
     * @param message what failed
     * @return the failure
     */
    private static MediaException.Io ioFailure(String message) {
        return new MediaException.Io(message, new IOException(message));
    }

    /**
     * Describes the output format a driver settled on.
     *
     * @param bytesPerLine the bytes per luma row, even and at least the width
     * @param sizeImage the bytes of one frame, at least the three planes
     * @param frameRate the frame rate the driver announces
     */
    record OutputFormat(int bytesPerLine, long sizeImage, Rational frameRate) {
    }
}
