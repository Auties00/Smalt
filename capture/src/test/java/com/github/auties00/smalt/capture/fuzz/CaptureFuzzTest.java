package com.github.auties00.smalt.capture.fuzz;

import com.code_intelligence.jazzer.junit.FuzzTest;
import com.github.auties00.smalt.capture.CameraPixelFormat;
import com.github.auties00.smalt.capture.exception.CaptureException;
import com.github.auties00.smalt.capture.internal.convert.CompressedFrames;
import com.github.auties00.smalt.capture.internal.linux.LinuxParsers;
import com.github.auties00.smalt.testkit.fuzz.Fuzz;

import java.util.Arrays;
import java.util.List;

/**
 * Fuzz targets of the protocol parsers of the capture backends: the D-Bus messages of the
 * session bus and the screen cast portal's responses, the SPA format pods PipeWire negotiates and those a
 * camera node offers, the pointer metadata of a screen cast's buffers, the Wayland events a compositor
 * answers an output listing with, and the compressed frames a camera passes through. Each input is one byte stream as
 * the backend would receive it; decoded D-Bus messages are encoded again.
 */
class CaptureFuzzTest {
    @FuzzTest
    void dbus(byte[] data) throws Exception {
        var run = Fuzz.start("dbus", CaptureException.class);
        if (run.value("decode", () -> LinuxParsers.dbus(data)).isPresent()) {
            run.output();
        }
    }

    @FuzzTest
    void spa(byte[] data) throws Exception {
        var run = Fuzz.start("spa", CaptureException.class);
        var format = run.value("read", () -> LinuxParsers.spa(data));
        if (format.isPresent() && format.get().isPresent()) {
            run.output();
        }
    }

    @FuzzTest
    void cameraFormats(byte[] data) throws Exception {
        var run = Fuzz.start("cameraFormats", CaptureException.class);
        var modes = run.value("read", () -> LinuxParsers.cameraFormats(data));
        if (modes.isPresent() && modes.get().isPresent()) {
            run.output();
        }
    }

    @FuzzTest
    void cursor(byte[] data) throws Exception {
        var run = Fuzz.start("cursor", CaptureException.class);
        var pointer = run.value("read", () -> LinuxParsers.cursor(data));
        if (pointer.isPresent() && pointer.get().isPresent()) {
            run.output();
        }
    }

    /**
     * Scans a camera frame for a key frame and rewrites it from length-prefixed NAL units to Annex B; the
     * first byte picks the codec (bit 0, HEVC when set) and the length prefix size (bits 1 and 2: 1, 2 or 4
     * bytes), the rest is the frame.
     */
    @FuzzTest
    void compressed(byte[] data) throws Exception {
        var run = Fuzz.start("compressed", CaptureException.class);
        if (data.length == 0) {
            run.reject("empty input");
            return;
        }
        var format = (data[0] & 1) == 0 ? CameraPixelFormat.H264 : CameraPixelFormat.HEVC;
        var lengthSize = switch ((data[0] >> 1) & 3) {
            case 0 -> 1;
            case 1 -> 2;
            default -> 4;
        };
        var frame = Arrays.copyOfRange(data, 1, data.length);
        var stream = run.value("annex-b", () -> CompressedFrames.toAnnexB(frame, frame.length, lengthSize, List.of()));
        if (stream.isPresent() && stream.get().length > 0) {
            var key = run.value("key frame", () -> CompressedFrames.keyFrame(format, stream.get(), stream.get().length));
            if (key.isPresent() && key.get()) {
                run.output();
            }
        }
    }

    @FuzzTest
    void wayland(byte[] data) throws Exception {
        var run = Fuzz.start("wayland", CaptureException.class);
        var screens = run.value("replay", () -> LinuxParsers.wayland(data));
        if (screens.isPresent() && !screens.get().isEmpty()) {
            run.output();
        }
    }
}
