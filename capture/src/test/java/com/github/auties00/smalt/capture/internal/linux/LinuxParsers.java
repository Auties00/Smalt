package com.github.auties00.smalt.capture.internal.linux;

import com.github.auties00.smalt.capture.CaptureDevice;
import com.github.auties00.smalt.capture.exception.CaptureException;
import com.github.auties00.smalt.capture.internal.convert.RgbLayout;

import java.lang.foreign.MemorySegment;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Exposes the Linux backend's protocol parsers to the fuzz targets of another package: D-Bus
 * messages, SPA format pods, camera node formats, screen cast pointer metadata and Wayland event streams.
 */
public final class LinuxParsers {
    private LinuxParsers() {
    }

    /**
     * Decodes the D-Bus messages a byte stream holds, as the session bus connection would, and reads
     * the screen cast streams of every portal response among them.
     *
     * @param data the bytes received from the bus
     * @return the number of messages decoded
     * @throws CaptureException.DeviceFailure if a message is malformed
     */
    public static int dbus(byte[] data) throws CaptureException.DeviceFailure, CaptureException {
        var offset = 0;
        var count = 0;
        while (offset < data.length) {
            var length = DBusMessage.length(data, offset, data.length - offset);
            if (length < 0 || length > data.length - offset) {
                throw new CaptureException.DeviceFailure("read D-Bus message", "a truncated D-Bus message");
            }
            var message = DBusMessage.decode(data, offset, length, fds -> new int[fds]);
            if (message.signature().equals("ua{sv}")) {
                ScreenCastPortal.streams((Map<?, ?>) message.body().get(1));
            }
            message.encode(message.serial() == 0 ? 1 : message.serial());
            offset += length;
            count++;
        }
        return count;
    }

    /**
     * Reads a negotiated video format.
     *
     * @param data the pod
     * @return the format, or empty when the pod is not a raw video format
     * @throws CaptureException.DeviceFailure if the pod is malformed
     */
    public static Optional<String> spa(byte[] data) throws CaptureException.DeviceFailure {
        return Optional.ofNullable(SpaPod.readVideoFormat(data)).map(Object::toString);
    }

    /**
     * Reads the offers of a camera node's {@code EnumFormat} parameter and the modes they make.
     *
     * @param data the pod
     * @return the modes, or empty when the pod offers none this backend reads
     * @throws CaptureException.DeviceFailure if the pod is malformed
     */
    public static Optional<String> cameraFormats(byte[] data) throws CaptureException.DeviceFailure {
        var modes = PipeWireCameraFormats.modes(PipeWireCameraFormats.offers(List.of(data)));
        return modes.isEmpty() ? Optional.empty() : Optional.of(modes.toString());
    }

    /**
     * Reads a screen cast's pointer metadata and draws the pointer over a small picture.
     *
     * @param data the {@code spa_meta_cursor} with its bitmap
     * @return the description of the pointer, or empty when the metadata shows no pointer image
     * @throws IllegalStateException if the drawing does not restore the picture
     */
    public static Optional<String> cursor(byte[] data) {
        var cursor = new ScreenCastCursor();
        cursor.update(MemorySegment.ofArray(data));
        if (!cursor.drawable()) {
            return Optional.empty();
        }
        var pixels = new byte[4 * 32 * 32];
        Arrays.fill(pixels, (byte) 0x40);
        var clean = pixels.clone();
        cursor.draw(pixels, 4 * 32, RgbLayout.BGRX, 32, 32);
        cursor.erase(pixels);
        if (!Arrays.equals(clean, pixels)) {
            throw new IllegalStateException("the pointer left marks on the picture");
        }
        return Optional.of("a pointer");
    }

    /**
     * Lists the outputs a recorded stream of compositor events describes.
     *
     * @param data the events
     * @return the screens
     * @throws CaptureException.DeviceFailure if an event is malformed or the events end before the listing completes
     */
    public static List<CaptureDevice.Screen> wayland(byte[] data) throws CaptureException.DeviceFailure {
        return WaylandOutputs.replay(data);
    }
}
