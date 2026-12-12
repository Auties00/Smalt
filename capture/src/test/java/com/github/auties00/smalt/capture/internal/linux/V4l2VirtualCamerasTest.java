package com.github.auties00.smalt.capture.internal.linux;

import com.github.auties00.smalt.capture.exception.CaptureException;
import com.github.auties00.smalt.image.ChromaFormat;
import com.github.auties00.smalt.image.ColorInfo;
import com.github.auties00.smalt.image.YuvPicture;
import com.github.auties00.smalt.track.Rational;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.nio.charset.StandardCharsets;
import java.util.Optional;

import static java.lang.foreign.ValueLayout.JAVA_BYTE;
import static java.lang.foreign.ValueLayout.JAVA_INT;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Drives the virtual camera probe and the output negotiation against a simulated driver that fills the
 * kernel structures as the Video4Linux2 specification defines them for {@code VIDIOC_QUERYCAP},
 * {@code VIDIOC_S_FMT} and {@code VIDIOC_S_PARM} on the output buffer type.
 */
@DisplayName("V4L2 virtual cameras")
class V4l2VirtualCamerasTest {
    /**
     * A simulated output node: its {@code VIDIOC_QUERYCAP} answer, and how it treats the format and the
     * frame interval.
     */
    private static final class FakeOutput implements V4l2Device {
        String driver = V4l2VirtualCameras.LOOPBACK_DRIVER;
        String card = "Smalt";
        int deviceCaps = V4l2.CAP_VIDEO_OUTPUT | V4l2.CAP_STREAMING;
        int formatError;
        int parmError;
        int bytesPerLine = -1;
        int sizeImage = -1;
        int forcedWidth = -1;
        int[] keptInterval;
        int lastFormatType;
        int lastParmType;
        int[] requestedInterval;

        @Override
        public int ioctl(long request, MemorySegment argument) {
            if (request == V4l2.VIDIOC_QUERYCAP) {
                var driverBytes = driver.getBytes(StandardCharsets.UTF_8);
                MemorySegment.copy(driverBytes, 0, argument, JAVA_BYTE, V4l2.CAPABILITY_DRIVER, driverBytes.length);
                var cardBytes = card.getBytes(StandardCharsets.UTF_8);
                MemorySegment.copy(cardBytes, 0, argument, JAVA_BYTE, V4l2.CAPABILITY_CARD, cardBytes.length);
                argument.set(JAVA_INT, V4l2.CAPABILITY_CAPABILITIES, deviceCaps | V4l2.CAP_DEVICE_CAPS
                        | V4l2.CAP_VIDEO_CAPTURE);
                argument.set(JAVA_INT, V4l2.CAPABILITY_DEVICE_CAPS, deviceCaps);
                return 0;
            }
            if (request == V4l2.VIDIOC_S_FMT) {
                lastFormatType = argument.get(JAVA_INT, V4l2.FORMAT_TYPE);
                if (formatError != 0) {
                    return formatError;
                }
                var pix = V4l2.FORMAT_PIX;
                if (forcedWidth > 0) {
                    argument.set(JAVA_INT, pix + V4l2.PIX_WIDTH, forcedWidth);
                }
                if (bytesPerLine >= 0) {
                    argument.set(JAVA_INT, pix + V4l2.PIX_BYTESPERLINE, bytesPerLine);
                }
                if (sizeImage >= 0) {
                    argument.set(JAVA_INT, pix + V4l2.PIX_SIZEIMAGE, sizeImage);
                }
                return 0;
            }
            if (request == V4l2.VIDIOC_S_PARM) {
                lastParmType = argument.get(JAVA_INT, V4l2.STREAMPARM_TYPE);
                requestedInterval = new int[]{argument.get(JAVA_INT, V4l2.STREAMPARM_OUTPUT_TIMEPERFRAME),
                        argument.get(JAVA_INT, V4l2.STREAMPARM_OUTPUT_TIMEPERFRAME + 4)};
                if (parmError != 0) {
                    return parmError;
                }
                if (keptInterval != null) {
                    argument.set(JAVA_INT, V4l2.STREAMPARM_OUTPUT_TIMEPERFRAME, keptInterval[0]);
                    argument.set(JAVA_INT, V4l2.STREAMPARM_OUTPUT_TIMEPERFRAME + 4, keptInterval[1]);
                }
                return 0;
            }
            return Posix.ENOTTY;
        }
    }

    @Test
    @DisplayName("a v4l2loopback node that offers output is a virtual camera named by its card")
    void loopbackOutput() {
        assertEquals(Optional.of("Smalt"), V4l2VirtualCameras.probe(new FakeOutput()));
    }

    @Test
    @DisplayName("a loopback node another producer feeds (exclusive_caps: capture only) is not")
    void fedLoopback() {
        var node = new FakeOutput();
        node.deviceCaps = V4l2.CAP_VIDEO_CAPTURE | V4l2.CAP_STREAMING;
        assertEquals(Optional.empty(), V4l2VirtualCameras.probe(node));
    }

    @Test
    @DisplayName("the output node of another driver (vivid) is not")
    void otherDriver() {
        var node = new FakeOutput();
        node.driver = "vivid";
        assertEquals(Optional.empty(), V4l2VirtualCameras.probe(node));
    }

    @Test
    @DisplayName("YU12 output is set on the output buffer type and the frame interval announced")
    void negotiate() throws CaptureException {
        var node = new FakeOutput();
        node.keptInterval = new int[]{1001, 30000};
        var format = V4l2VirtualCameraSession.negotiate(node, "/dev/video9", 320, 240, new Rational(60000, 2002));
        assertEquals(V4l2.BUF_TYPE_VIDEO_OUTPUT, node.lastFormatType);
        assertEquals(V4l2.BUF_TYPE_VIDEO_OUTPUT, node.lastParmType);
        assertArrayEquals(new int[]{1001, 30000}, node.requestedInterval);
        assertEquals(320, format.bytesPerLine());
        assertEquals(320 * 240 * 3 / 2, format.sizeImage());
        assertEquals(new Rational(30000, 1001), format.frameRate());
    }

    @Test
    @DisplayName("a driver that keeps no frame interval still takes the frames at the requested rate")
    void noFrameInterval() throws CaptureException {
        var node = new FakeOutput();
        node.parmError = Posix.ENOTTY;
        var format = V4l2VirtualCameraSession.negotiate(node, "/dev/video9", 64, 48, new Rational(25, 1));
        assertEquals(new Rational(25, 1), format.frameRate());
    }

    @Test
    @DisplayName("a driver row pitch wider than the picture lays the planes out at that pitch")
    void paddedPitch() throws CaptureException {
        var node = new FakeOutput();
        node.bytesPerLine = 8;
        node.sizeImage = 0;
        var format = V4l2VirtualCameraSession.negotiate(node, "/dev/video9", 4, 2, new Rational(30, 1));
        assertEquals(8, format.bytesPerLine());
        assertEquals(8 * 2 + 4 + 4, format.sizeImage());
        var picture = YuvPicture.builder().size(4, 2).chromaFormat(ChromaFormat.YUV420).color(ColorInfo.BT601_LIMITED)
                .luma(new byte[]{1, 2, 3, 4, 5, 6, 7, 8}, 4).chroma(new byte[]{20, 21}, new byte[]{30, 31}, 2).build();
        try (var arena = Arena.ofConfined()) {
            var frame = arena.allocate(format.sizeImage());
            V4l2VirtualCameraSession.pack(picture, frame, format, 2);
            assertArrayEquals(new byte[]{1, 2, 3, 4, 0, 0, 0, 0, 5, 6, 7, 8, 0, 0, 0, 0, 20, 21, 0, 0, 30, 31, 0, 0},
                    frame.toArray(JAVA_BYTE));
        }
    }

    @Test
    @DisplayName("a busy node and a changed size are reported")
    void refusals() {
        var busy = new FakeOutput();
        busy.formatError = Posix.EBUSY;
        assertThrows(CaptureException.DeviceBusy.class,
                () -> V4l2VirtualCameraSession.negotiate(busy, "/dev/video9", 64, 48, new Rational(30, 1)));
        var resized = new FakeOutput();
        resized.forcedWidth = 640;
        var failure = assertThrows(CaptureException.Unsupported.class,
                () -> V4l2VirtualCameraSession.negotiate(resized, "/dev/video9", 64, 48, new Rational(30, 1)));
        assertTrue(failure.getMessage().contains("640x48"), failure.getMessage());
    }
}
