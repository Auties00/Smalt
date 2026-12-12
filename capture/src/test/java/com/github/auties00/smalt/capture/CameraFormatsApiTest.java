package com.github.auties00.smalt.capture;

import com.github.auties00.smalt.capture.exception.CaptureException;
import com.github.auties00.smalt.image.ChromaFormat;
import com.github.auties00.smalt.image.ColorInfo;
import com.github.auties00.smalt.image.YuvPicture;
import com.github.auties00.smalt.track.Codec;
import com.github.auties00.smalt.track.Rational;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Checks the public description of camera formats, positions and controls, and the arguments the camera
 * verbs refuse before reaching the operating system.
 */
@DisplayName("camera formats, positions and photos")
class CameraFormatsApiTest {
    private static final CaptureDevice.Camera CAMERA = new CaptureDevice.Camera("camera", "Camera", List.of());

    @Test
    @DisplayName("a mode without a format leaves the choice to the session; one with a format matches only it")
    void modes() {
        var any = CaptureMode.of(1280, 720, 30);
        assertNull(any.format());
        assertEquals(new CaptureMode(1280, 720, new Rational(30, 1), null), any);
        var mjpeg = any.withFormat(CameraPixelFormat.MJPEG);
        assertEquals(CaptureMode.of(1280, 720, 30, CameraPixelFormat.MJPEG), mjpeg);
        assertTrue(any.matches(mjpeg));
        assertTrue(mjpeg.matches(new CaptureMode(1280, 720, new Rational(60, 2), CameraPixelFormat.MJPEG)));
        assertFalse(mjpeg.matches(any.withFormat(CameraPixelFormat.YUV422)));
        assertFalse(any.matches(CaptureMode.of(1280, 720, 25, CameraPixelFormat.MJPEG)));
        assertFalse(any.matches(CaptureMode.of(640, 480, 30, CameraPixelFormat.MJPEG)));
        assertThrows(NullPointerException.class, () -> any.matches(null));
    }

    @Test
    @DisplayName("the families name their codec, and only H.264 and HEVC need a compressed session")
    void families() {
        for (var family : CameraPixelFormat.values()) {
            assertEquals(family.codec() != Codec.RAW_VIDEO, family.compressed(), family.name());
        }
        assertEquals(Codec.MJPEG, CameraPixelFormat.MJPEG.codec());
        assertEquals(Codec.H264, CameraPixelFormat.H264.codec());
        assertEquals(Codec.HEVC, CameraPixelFormat.HEVC.codec());
        assertTrue(CameraPixelFormat.MJPEG.decodable());
        assertTrue(CameraPixelFormat.BAYER_HIGH_DEPTH.decodable());
        assertFalse(CameraPixelFormat.H264.decodable());
        assertFalse(CameraPixelFormat.HEVC.decodable());
    }

    @Test
    @DisplayName("a camera described without a position has an unknown one")
    void positions() {
        assertEquals(CameraPosition.UNKNOWN, CAMERA.position());
        var front = new CaptureDevice.Camera("c", "C", List.of(), CameraPosition.FRONT);
        assertEquals(CameraPosition.FRONT, front.position());
        assertThrows(NullPointerException.class, () -> new CaptureDevice.Camera("c", "C", List.of(), null));
    }

    @Test
    @DisplayName("picture sessions refuse H.264 and HEVC; compressed sessions refuse uncompressed and open modes")
    void verbs() {
        var h264 = CaptureMode.of(1920, 1080, 30, CameraPixelFormat.H264);
        var failure = assertThrows(CaptureException.Unsupported.class, () -> VideoDevices.openCapture(CAMERA, h264));
        assertEquals("camera pixel format", failure.feature());
        assertThrows(CaptureException.Unsupported.class,
                () -> VideoDevices.openCapture(CAMERA, h264.withFormat(CameraPixelFormat.HEVC)));
        assertThrows(IllegalArgumentException.class,
                () -> VideoDevices.openCompressedCapture(CAMERA, h264.withFormat(CameraPixelFormat.YUV422)));
        assertThrows(IllegalArgumentException.class, () -> VideoDevices.openCompressedCapture(CAMERA, h264.withFormat(null)));
        assertThrows(NullPointerException.class, () -> VideoDevices.openCompressedCapture(null, h264));
        assertThrows(NullPointerException.class, () -> VideoDevices.openCompressedCapture(CAMERA, null));
        assertThrows(NullPointerException.class, () -> VideoDevices.capturePhoto(null));
    }

    @Test
    @DisplayName("a photo copies the next frame's planes, and a stopped camera fails it")
    void photo() throws CaptureException, InterruptedException {
        var picture = YuvPicture.allocate(4, 2, ChromaFormat.YUV420, false, ColorInfo.BT709_LIMITED);
        Arrays.fill(picture.y(), (byte) 77);
        Arrays.fill(picture.u(), (byte) 99);
        var session = new FixedSession(new VideoCaptureSession.Frame(picture, 5));
        var photo = session.capturePhoto();
        assertNotSame(picture.y(), photo.y());
        assertArrayEquals(picture.y(), photo.y());
        assertArrayEquals(picture.u(), photo.u());
        assertArrayEquals(picture.v(), photo.v());
        assertEquals(picture.color(), photo.color());
        Arrays.fill(picture.y(), (byte) 1);
        assertEquals(77, photo.y()[0]);
        assertThrows(CaptureException.DeviceUnavailable.class, session::capturePhoto);
    }

    /**
     * A camera session that delivers one frame, then the end.
     */
    private static final class FixedSession implements CameraCaptureSession {
        private VideoCaptureSession.Frame frame;

        FixedSession(VideoCaptureSession.Frame frame) {
            this.frame = frame;
        }

        @Override
        public CaptureDevice.Camera device() {
            return CAMERA;
        }

        @Override
        public CameraControls controls() {
            throw new UnsupportedOperationException();
        }

        @Override
        public int width() {
            return 4;
        }

        @Override
        public int height() {
            return 2;
        }

        @Override
        public Frame read() {
            var next = frame;
            frame = null;
            return next;
        }

        @Override
        public void close() {
        }
    }
}
