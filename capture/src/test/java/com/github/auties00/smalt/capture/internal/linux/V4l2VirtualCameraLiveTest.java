package com.github.auties00.smalt.capture.internal.linux;

import com.github.auties00.smalt.capture.VideoDevices;
import com.github.auties00.smalt.capture.VirtualCamera;
import com.github.auties00.smalt.capture.VirtualCameraSession;
import com.github.auties00.smalt.capture.exception.CaptureException;
import com.github.auties00.smalt.image.ChromaFormat;
import com.github.auties00.smalt.image.ColorInfo;
import com.github.auties00.smalt.image.YuvPicture;
import com.github.auties00.smalt.testkit.Oracle;
import com.github.auties00.smalt.testkit.Skip;
import com.github.auties00.smalt.track.Rational;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Feeds a {@code v4l2loopback} node that no other process feeds, named by {@code SMALT_TEST_VIRTUAL_CAMERA}
 * (CI adds one with {@code v4l2loopback-ctl add -x 1}), and reads it back as a camera: with ffmpeg's
 * {@code v4l2} input, an independent reader whose frames must equal the written pictures byte for byte, and
 * with this library's own camera capture. A node becomes a camera with its first picture, and a reader that joins may
 * first receive buffers the driver has not filled yet, which are all zero: no picture is, since its samples are at
 * least 16.
 */
@DisplayName("Linux virtual camera (live)")
@EnabledOnOs(value = OS.LINUX, disabledReason = "[platform:linux] the Linux backend runs only on Linux")
class V4l2VirtualCameraLiveTest {
    private static final int WIDTH = 320;

    private static final int HEIGHT = 240;

    /**
     * The frames read to find the pictures after the unfilled buffers.
     */
    private static final int FRAMES = 16;

    /**
     * Builds the test picture: a luma ramp along both axes and chroma that changes per row and column, so a
     * shifted row, a swapped plane or a wrong pitch changes the bytes.
     */
    private static YuvPicture picture() {
        var picture = YuvPicture.allocate(WIDTH, HEIGHT, ChromaFormat.YUV420, false, ColorInfo.BT601_LIMITED);
        for (var y = 0; y < HEIGHT; y++) {
            for (var x = 0; x < WIDTH; x++) {
                picture.y()[y * picture.yStride() + x] = (byte) (16 + (x + 2 * y) % 220);
            }
        }
        for (var y = 0; y < picture.chromaHeight(); y++) {
            for (var x = 0; x < picture.chromaWidth(); x++) {
                picture.u()[y * picture.uvStride() + x] = (byte) (16 + (3 * x) % 224);
                picture.v()[y * picture.uvStride() + x] = (byte) (16 + (5 * y) % 224);
            }
        }
        return picture;
    }

    /**
     * Returns the picture as one tightly packed {@code yuv420p} frame.
     */
    private static byte[] i420(YuvPicture picture) {
        var frame = new byte[WIDTH * HEIGHT * 3 / 2];
        for (var y = 0; y < HEIGHT; y++) {
            System.arraycopy(picture.y(), y * picture.yStride(), frame, y * WIDTH, WIDTH);
        }
        var chroma = (WIDTH / 2) * (HEIGHT / 2);
        for (var y = 0; y < HEIGHT / 2; y++) {
            System.arraycopy(picture.u(), y * picture.uvStride(), frame, WIDTH * HEIGHT + y * (WIDTH / 2), WIDTH / 2);
            System.arraycopy(picture.v(), y * picture.uvStride(), frame, WIDTH * HEIGHT + chroma + y * (WIDTH / 2),
                    WIDTH / 2);
        }
        return frame;
    }

    /**
     * Returns whether a picture was converted from a buffer the driver had not filled.
     */
    private static boolean blank(YuvPicture picture) {
        for (var y = 0; y < HEIGHT; y++) {
            for (var x = 0; x < WIDTH; x++) {
                if (picture.y()[y * picture.yStride() + x] != 0) {
                    return false;
                }
            }
        }
        return true;
    }

    /**
     * Returns the configured loopback node as a listed virtual camera.
     */
    private static VirtualCamera camera() throws CaptureException {
        var path = Skip.setting("smalt.test.virtualCamera", "SMALT_TEST_VIRTUAL_CAMERA");
        Skip.unlessDevice(!path.isEmpty(), "virtual-camera", "set SMALT_TEST_VIRTUAL_CAMERA to an unfed v4l2loopback node");
        var camera = VideoDevices.virtualCameras().stream()
                .filter(candidate -> {
                    try {
                        return Path.of(candidate.id()).toRealPath().equals(Path.of(path).toRealPath());
                    } catch (IOException exception) {
                        return false;
                    }
                })
                .findFirst();
        Skip.unlessDevice(camera.isPresent(), "virtual-camera", path + " is not an unfed v4l2loopback output node");
        return camera.get();
    }

    /**
     * Writes the picture at 15 frames per second on a thread until stopped.
     */
    private static Thread feed(VirtualCameraSession session, YuvPicture picture,
                               AtomicReference<Throwable> failure) {
        return Thread.ofPlatform().daemon().start(() -> {
            try {
                while (!Thread.currentThread().isInterrupted()) {
                    session.write(picture);
                    Thread.sleep(66);
                }
            } catch (InterruptedException stopped) {
                Thread.currentThread().interrupt();
            } catch (IllegalStateException closed) {
                // The test closed the session while the thread was between two writes.
            } catch (Throwable throwable) {
                failure.set(throwable);
            }
        });
    }

    @Test
    @DisplayName("ffmpeg's v4l2 input reads the written pictures byte for byte")
    void ffmpegReadsWrittenFrames() throws CaptureException {
        var camera = camera();
        var picture = picture();
        var expected = i420(picture);
        assertTimeoutPreemptively(Duration.ofSeconds(60), () -> {
            var failure = new AtomicReference<Throwable>();
            try (var session = VideoDevices.openVirtualCamera(camera, WIDTH, HEIGHT, new Rational(15, 1))) {
                assertEquals(WIDTH, session.width());
                assertEquals(HEIGHT, session.height());
                assertEquals(new Rational(15, 1), session.frameRate());
                session.write(picture);
                var writer = feed(session, picture, failure);
                try {
                    var output = Oracle.run(Oracle.Tool.FFMPEG, Duration.ofSeconds(30), List.of("-nostdin", "-v", "error",
                            "-f", "v4l2", "-i", Path.of(camera.id()).toRealPath().toString(), "-frames:v",
                            Integer.toString(FRAMES),
                            "-f", "rawvideo", "-pix_fmt", "yuv420p", "-"));
                    assertEquals(FRAMES * expected.length, output.length);
                    var blank = new byte[expected.length];
                    var first = 0;
                    while (first < FRAMES && Arrays.equals(blank, 0, blank.length, output, first * blank.length,
                            (first + 1) * blank.length)) {
                        first++;
                    }
                    assertTrue(first <= FRAMES / 2, first + " of " + FRAMES + " frames are unfilled buffers");
                    for (var index = first; index < FRAMES; index++) {
                        assertArrayEquals(expected, Arrays.copyOfRange(output, index * expected.length,
                                (index + 1) * expected.length), "frame " + index);
                    }
                } finally {
                    writer.interrupt();
                    writer.join();
                }
            }
            assertNull(failure.get());
        });
    }

    @Test
    @DisplayName("the fed node is a camera this library captures the pictures from")
    void captureReadsWrittenFrames() throws CaptureException {
        var camera = camera();
        var picture = picture();
        assertTimeoutPreemptively(Duration.ofSeconds(60), () -> {
            var failure = new AtomicReference<Throwable>();
            try (var session = VideoDevices.openVirtualCamera(camera, WIDTH, HEIGHT, new Rational(15, 1))) {
                session.write(picture);
                var writer = feed(session, picture, failure);
                try {
                    var source = VideoDevices.camera(camera.id());
                    assertTrue(source.isPresent(), "a fed loopback node is a camera");
                    try (var capture = VideoDevices.openCapture(source.get())) {
                        assertEquals(WIDTH, capture.width());
                        assertEquals(HEIGHT, capture.height());
                        YuvPicture read;
                        var frames = 0;
                        do {
                            var frame = capture.read();
                            assertNotNull(frame);
                            read = frame.picture();
                        } while (++frames < FRAMES && blank(read));
                        for (var y = 0; y < HEIGHT; y++) {
                            assertArrayEquals(Arrays.copyOfRange(picture.y(), y * picture.yStride(), y * picture.yStride() + WIDTH),
                                    Arrays.copyOfRange(read.y(), y * read.yStride(), y * read.yStride() + WIDTH), "luma row " + y);
                        }
                    }
                } finally {
                    writer.interrupt();
                    writer.join();
                }
            }
            assertNull(failure.get());
        });
    }

    @Test
    @DisplayName("a closed session refuses writes, and a picture of another size is refused")
    void refusals() throws CaptureException {
        var camera = camera();
        var session = VideoDevices.openVirtualCamera(camera, WIDTH, HEIGHT, new Rational(30, 1));
        assertThrows(IllegalArgumentException.class, () -> session.write(
                YuvPicture.allocate(WIDTH / 2, HEIGHT, ChromaFormat.YUV420, false, ColorInfo.BT601_LIMITED)));
        session.close();
        session.close();
        assertThrows(IllegalStateException.class, () -> session.write(picture()));
    }
}
