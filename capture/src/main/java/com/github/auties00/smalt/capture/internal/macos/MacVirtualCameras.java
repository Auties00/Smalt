package com.github.auties00.smalt.capture.internal.macos;

import com.github.auties00.smalt.capture.VirtualCamera;
import com.github.auties00.smalt.capture.VirtualCameraSession;
import com.github.auties00.smalt.capture.exception.CaptureException;
import com.github.auties00.smalt.track.Rational;

import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Collectors;

import static java.lang.foreign.ValueLayout.ADDRESS;

/**
 * Finds and opens the sink streams of the Core Media I/O camera extensions.
 *
 * <p>A camera extension ({@code CMIOExtension}, macOS 12.3 and later) publishes a device that every
 * application lists as a camera; an extension made to be fed declares a sink stream on it, an output stream
 * ({@code kCMIOStreamPropertyDirection} {@code 0}) whose sample buffers it shows on its source stream. Such a
 * device is a virtual camera, identified by its {@code kCMIODevicePropertyDeviceUID}.
 */
final class MacVirtualCameras {
    /**
     * The value of {@code kCMIOStreamPropertyDirection} of an output stream.
     */
    private static final long DIRECTION_OUTPUT = 0;

    /**
     * Prevents instantiation.
     */
    private MacVirtualCameras() {
        throw new AssertionError();
    }

    /**
     * Lists the devices that have a sink stream.
     *
     * @return the virtual cameras, in the system's device order
     */
    static List<VirtualCamera> list() {
        var cameras = new ArrayList<VirtualCamera>();
        for (var device : CoreMediaIo.objectIds(CoreMediaIo.SYSTEM_OBJECT, CoreMediaIo.HARDWARE_DEVICES)) {
            if (sinkStream(device) == 0) {
                continue;
            }
            var uid = CoreMediaIo.string(device, CoreMediaIo.DEVICE_UID);
            if (uid == null || uid.isEmpty()) {
                continue;
            }
            var name = CoreMediaIo.string(device, CoreMediaIo.OBJECT_NAME);
            cameras.add(new VirtualCamera(uid, name == null || name.isEmpty() ? uid : name));
        }
        return List.copyOf(cameras);
    }

    /**
     * Opens the sink stream of a virtual camera.
     *
     * @param camera the virtual camera
     * @param width the picture width, positive and even
     * @param height the picture height, positive and even
     * @param frameRate the frame rate stamped on the samples
     * @return the session
     * @throws CaptureException if the device is gone or its stream cannot be started
     * @throws CaptureException.Unsupported if the sink offers no format of the size this backend fills
     */
    static VirtualCameraSession open(VirtualCamera camera, int width, int height, Rational frameRate)
            throws CaptureException {
        var device = 0;
        for (var candidate : CoreMediaIo.objectIds(CoreMediaIo.SYSTEM_OBJECT, CoreMediaIo.HARDWARE_DEVICES)) {
            if (camera.id().equals(CoreMediaIo.string(candidate, CoreMediaIo.DEVICE_UID))) {
                device = candidate;
                break;
            }
        }
        if (device == 0) {
            throw new CaptureException.DeviceUnavailable("the virtual camera " + camera.id() + " is not connected");
        }
        var stream = sinkStream(device);
        if (stream == 0) {
            throw new CaptureException.Unsupported("virtual camera", camera.name() + " has no sink stream");
        }
        var pixelFormat = selectFormat(stream, camera, width, height);
        try (var arena = Arena.ofConfined()) {
            var queueOut = arena.allocate(ADDRESS);
            var status = CoreMediaIo.copyQueue(stream, queueOut);
            if (status != CoreMediaIo.SUCCESS) {
                throw CoreMediaIo.failure("CMIOStreamCopyBufferQueue", status, camera.name());
            }
            var queue = queueOut.get(ADDRESS, 0);
            status = CoreMediaIo.start(device, stream);
            if (status != CoreMediaIo.SUCCESS) {
                CoreFoundation.release(queue);
                throw CoreMediaIo.failure("CMIODeviceStartStream", status, camera.name() + ", which another application may be feeding");
            }
            return new MacVirtualCameraSession(camera, device, stream, queue, pixelFormat, width, height, frameRate);
        }
    }

    /**
     * Returns the first sink stream of a device.
     *
     * @param device the device identifier
     * @return the stream, or {@code 0} when the device has none
     */
    private static int sinkStream(int device) {
        for (var stream : CoreMediaIo.objectIds(device, CoreMediaIo.DEVICE_STREAMS)) {
            if (CoreMediaIo.integer(stream, CoreMediaIo.STREAM_DIRECTION) == DIRECTION_OUTPUT) {
                return stream;
            }
        }
        return 0;
    }

    /**
     * Makes a format of the picture size current on a sink stream.
     *
     * @param stream the sink stream
     * @param camera the camera, for messages
     * @param width the picture width
     * @param height the picture height
     * @return the pixel format of the current format
     * @throws CaptureException.Unsupported if no offered format fits, or the fitting one cannot be made current
     */
    private static int selectFormat(int stream, VirtualCamera camera, int width, int height)
            throws CaptureException.Unsupported {
        var offered = new ArrayList<SinkFormat>();
        var descriptions = CoreMediaIo.copyObject(stream, CoreMediaIo.STREAM_FORMATS);
        var current = CoreMediaIo.copyObject(stream, CoreMediaIo.STREAM_FORMAT);
        try {
            var count = ObjC.isNull(descriptions) ? 0 : CoreFoundation.arrayCount(descriptions);
            for (var index = 0L; index < count; index++) {
                offered.add(SinkFormat.of(CoreFoundation.arrayValue(descriptions, index)));
            }
            var now = ObjC.isNull(current) ? null : SinkFormat.of(current);
            var chosen = SinkFormat.choose(offered, now, width, height);
            if (chosen == null) {
                throw new CaptureException.Unsupported("virtual camera", camera.name() + " takes no " + width
                        + "x"
                        + height + " picture in y420, 420v, 420f, 2vuy, yuvs or BGRA (it offers "
                        + describe(offered.isEmpty() && now != null ? List.of(now) : offered) + ")");
            }
            if (chosen.equals(now)) {
                return chosen.pixelFormat();
            }
            var index = offered.indexOf(chosen);
            if (!CoreMediaIo.setObject(stream, CoreMediaIo.STREAM_FORMAT, CoreFoundation.arrayValue(descriptions, index))) {
                throw new CaptureException.Unsupported("virtual camera", camera.name() + " offers " + chosen
                        + " but does not let it be selected (its current format is " + now + ")");
            }
            return chosen.pixelFormat();
        } finally {
            CoreFoundation.release(current);
            CoreFoundation.release(descriptions);
        }
    }

    /**
     * Lists formats for a message.
     *
     * @param formats the formats to describe
     * @return their descriptions, or {@code nothing}
     */
    private static String describe(List<SinkFormat> formats) {
        return formats.isEmpty() ? "nothing" : formats.stream().map(SinkFormat::toString).collect(Collectors.joining(", "));
    }

    /**
     * A format a sink stream offers: its size and Core Video pixel format.
     *
     * @param width the width in pixels
     * @param height the height in pixels
     * @param pixelFormat the media subtype, a Core Video pixel format
     */
    record SinkFormat(int width, int height, int pixelFormat) {
        /**
         * The pixel formats this backend fills, in order of preference: the planar layout keeps the
         * pictures' planes, the semi-planar ones their samples, the packed 4:2:2 ones repeat each chroma row,
         * and the packed RGB one, last, converts the pictures.
         */
        static final List<Integer> FILLED = List.of(FourCc.PLANAR_420, FourCc.NV12_VIDEO_RANGE,
                FourCc.NV12_FULL_RANGE, FourCc.UYVY, FourCc.YUYV, FourCc.BGRA);

        /**
         * Reads a format description.
         *
         * @param description the {@code CMFormatDescriptionRef}
         * @return the format
         */
        static SinkFormat of(MemorySegment description) {
            var dimensions = CoreMedia.dimensions(description);
            return new SinkFormat(dimensions[0], dimensions[1], CoreMedia.mediaSubtype(description));
        }

        /**
         * Chooses the format to feed a sink with.
         *
         * <p>The current format wins when it has the size and a filled pixel format, since it needs no
         * change, unless it is {@code BGRA} and a Y'CbCr format of the size is offered; otherwise the offered
         * format of the size whose pixel format comes first in {@link #FILLED}.
         *
         * @param offered the formats the sink offers
         * @param current the sink's current format, or {@code null} when it reports none
         * @param width the picture width
         * @param height the picture height
         * @return the format, or {@code null} when none fits
         */
        static SinkFormat choose(List<SinkFormat> offered, SinkFormat current, int width, int height) {
            SinkFormat best = null;
            for (var format : offered) {
                if (format.fits(width, height)
                        && (best == null || FILLED.indexOf(format.pixelFormat) < FILLED.indexOf(best.pixelFormat))) {
                    best = format;
                }
            }
            if (current != null && current.fits(width, height)
                    && (current.pixelFormat != FourCc.BGRA || best == null || best.pixelFormat == FourCc.BGRA)) {
                return current;
            }
            return best;
        }

        /**
         * Returns whether this format has a size and a pixel format this backend fills, the RGBA form of a picture
         * of a {@code BGRA} format fitting one array.
         *
         * @param width the session width in pixels
         * @param height the session height in pixels
         * @return whether it fits
         */
        boolean fits(int width, int height) {
            return this.width == width && this.height == height && FILLED.contains(pixelFormat)
                    && (pixelFormat != FourCc.BGRA || (long) width * height <= (Integer.MAX_VALUE - 8) / 4);
        }

        @Override
        public String toString() {
            return width + "x" + height + " " + FourCc.toString(pixelFormat);
        }
    }
}
