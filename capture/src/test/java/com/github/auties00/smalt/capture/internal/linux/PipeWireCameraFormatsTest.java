package com.github.auties00.smalt.capture.internal.linux;

import com.github.auties00.smalt.capture.CameraPixelFormat;
import com.github.auties00.smalt.capture.CameraPosition;
import com.github.auties00.smalt.capture.CaptureMode;
import com.github.auties00.smalt.capture.exception.CaptureException;
import com.github.auties00.smalt.capture.internal.convert.RgbLayout;
import com.github.auties00.smalt.image.ColorRange;
import com.github.auties00.smalt.image.MatrixCoefficients;
import com.github.auties00.smalt.track.Rational;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.SplittableRandom;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Reads the {@code EnumFormat} parameters of PipeWire camera nodes, laid out by hand from the SPA pod
 * definitions (spa/pod/pod.h, spa/param/format.h, spa/param/video/raw.h, spa/param/video/color.h) in the
 * shapes PipeWire's {@code v4l2} plugin (one format, one size, an enumeration of rates) and
 * {@code libcamera} plugin (an enumeration of formats, a size range) build them, and checks the offers,
 * modes, chosen offers, colors and node properties derived from them.
 */
@DisplayName("PipeWire camera formats")
class PipeWireCameraFormatsTest {
    /** Builds pods by hand, independently of SpaPod's writer. */
    private static final class Pod {
        final ByteBuffer buffer = ByteBuffer.allocate(2048).order(ByteOrder.nativeOrder());
        final List<Integer> starts = new ArrayList<>();

        Pod begin(int type) {
            starts.add(buffer.position());
            buffer.putInt(0).putInt(type);
            return this;
        }

        Pod end() {
            var start = starts.removeLast();
            buffer.putInt(start, buffer.position() - start - 8);
            while (buffer.position() % 8 != 0) {
                buffer.put((byte) 0);
            }
            return this;
        }

        Pod ints(int... values) {
            for (var value : values) {
                buffer.putInt(value);
            }
            return this;
        }

        Pod id(int key, int value) {
            return ints(key, 0, 4, SpaPod.TYPE_ID, value, 0);
        }

        /** A choice property: the key, flags 0, the choice of a child type and size, then the values. */
        Pod choice(int key, int choice, int childType, int childSize, int... values) {
            ints(key, 0);
            begin(SpaPod.TYPE_CHOICE).ints(choice, 0, childSize, childType).ints(values);
            return end();
        }

        static Pod format(int param, int subtype) {
            return new Pod().begin(SpaPod.TYPE_OBJECT).ints(SpaPod.OBJECT_FORMAT, param)
                    .id(SpaPod.KEY_MEDIA_TYPE, SpaPod.MEDIA_VIDEO).id(SpaPod.KEY_MEDIA_SUBTYPE, subtype);
        }

        byte[] bytes() {
            return Arrays.copyOf(buffer.array(), buffer.position());
        }
    }

    /** The v4l2 plugin's shape: YUY2 at 640x480 with an enumeration of 30 (default), 30, 15 and 5 frames per second. */
    static byte[] v4l2Yuyv() {
        return Pod.format(SpaPod.PARAM_ENUM_FORMAT, SpaPod.SUBTYPE_RAW)
                .id(SpaPod.KEY_VIDEO_FORMAT, 4)
                .ints(SpaPod.KEY_VIDEO_SIZE, 0, 8, SpaPod.TYPE_RECTANGLE, 640, 480)
                .choice(SpaPod.KEY_VIDEO_FRAMERATE, SpaPod.CHOICE_ENUM, SpaPod.TYPE_FRACTION, 8, 30, 1, 30, 1, 15, 1, 5, 1)
                .end().bytes();
    }

    /** The v4l2 plugin's shape for Motion-JPEG: no format key, 1920x1080 at an enumeration of 30 and 60. */
    static byte[] v4l2Mjpeg() {
        return Pod.format(SpaPod.PARAM_ENUM_FORMAT, SpaPod.SUBTYPE_MJPG)
                .ints(SpaPod.KEY_VIDEO_SIZE, 0, 8, SpaPod.TYPE_RECTANGLE, 1920, 1080)
                .choice(SpaPod.KEY_VIDEO_FRAMERATE, SpaPod.CHOICE_ENUM, SpaPod.TYPE_FRACTION, 8, 60, 1, 60, 1, 30, 1)
                .end().bytes();
    }

    /** The libcamera plugin's shape: NV12 or YUY2, a size range defaulting to 1280x720 up to 2592x1944, 30 fps. */
    static byte[] libcamera() {
        return Pod.format(SpaPod.PARAM_ENUM_FORMAT, SpaPod.SUBTYPE_RAW)
                .choice(SpaPod.KEY_VIDEO_FORMAT, SpaPod.CHOICE_ENUM, SpaPod.TYPE_ID, 4, 23, 23, 4)
                .choice(SpaPod.KEY_VIDEO_SIZE, SpaPod.CHOICE_RANGE, SpaPod.TYPE_RECTANGLE, 8, 1280, 720, 32, 32, 2592, 1944)
                .ints(SpaPod.KEY_VIDEO_FRAMERATE, 0, 8, SpaPod.TYPE_FRACTION, 30, 1)
                .end().bytes();
    }

    @Test
    @DisplayName("an EnumFormat is read property by property, plain values and choices alike")
    void readObject() throws CaptureException.DeviceFailure {
        var properties = SpaPod.readObject(libcamera());
        assertEquals(SpaPod.MEDIA_VIDEO, PipeWireCameraFormats.single(properties.get(SpaPod.KEY_MEDIA_TYPE)));
        var formats = properties.get(SpaPod.KEY_VIDEO_FORMAT);
        assertEquals(SpaPod.CHOICE_ENUM, formats.choice());
        assertEquals(SpaPod.TYPE_ID, formats.type());
        assertEquals(List.of(23, 4), formats.alternatives().stream().map(value -> value[0]).toList(), "the default, then the distinct alternatives");
        var sizes = properties.get(SpaPod.KEY_VIDEO_SIZE);
        assertEquals(SpaPod.CHOICE_RANGE, sizes.choice());
        assertArrayEquals(new int[]{1280, 720}, sizes.fixed());
        assertEquals(List.of("1280x720", "2592x1944"), sizes.alternatives().stream().map(value -> value[0] + "x" + value[1]).toList(),
                "a range contributes its default and its maximum");
        var rate = properties.get(SpaPod.KEY_VIDEO_FRAMERATE);
        assertEquals(SpaPod.CHOICE_NONE, rate.choice());
        assertArrayEquals(new int[]{30, 1}, rate.fixed());
        assertNull(SpaPod.readObject(new Pod().begin(SpaPod.TYPE_ID).ints(3).end().bytes()), "a pod that is no object");
        assertNull(SpaPod.readObject(new Pod().begin(SpaPod.TYPE_OBJECT).ints(SpaPod.OBJECT_PARAM_BUFFERS, 5).end().bytes()),
                "an object that is no format");
    }

    @Test
    @DisplayName("the offers of every parameter are listed and become modes ordered as the V4L2 cameras' modes")
    void offersAndModes() throws CaptureException.DeviceFailure {
        var offers = PipeWireCameraFormats.offers(List.of(v4l2Yuyv(), v4l2Mjpeg(), libcamera()));
        var described = offers.stream().map(offer -> offer.offer().format() + " " + offer.offer().width() + "x"
                + offer.offer().height() + "@" + offer.offer().rate().numerator() + " spa " + offer.subtype() + "/" + offer.format()).toList();
        assertEquals(List.of(
                "YUYV 640x480@30 spa 1/4",
                "YUYV 640x480@15 spa 1/4",
                "YUYV 640x480@5 spa 1/4",
                "MJPEG 1920x1080@60 spa 131074/0",
                "MJPEG 1920x1080@30 spa 131074/0",
                "NV12 1280x720@30 spa 1/23",
                "NV12 2592x1944@30 spa 1/23",
                "YUYV 1280x720@30 spa 1/4",
                "YUYV 2592x1944@30 spa 1/4"), described);
        var modes = PipeWireCameraFormats.modes(offers);
        assertEquals(new CaptureMode(2592, 1944, new Rational(30, 1), CameraPixelFormat.YUV420), modes.getFirst());
        assertEquals(new CaptureMode(640, 480, new Rational(5, 1), CameraPixelFormat.YUV422), modes.getLast());
        assertTrue(modes.contains(CaptureMode.of(1920, 1080, 60, CameraPixelFormat.MJPEG)));
        assertEquals(modes.size(), modes.stream().distinct().count());
    }

    @Test
    @DisplayName("an offer is chosen by mode and family, the default is 1280x720 at 30, and a missing mode is unsupported")
    void select() throws CaptureException.DeviceFailure, CaptureException.Unsupported {
        var offers = PipeWireCameraFormats.offers(List.of(v4l2Yuyv(), v4l2Mjpeg(), libcamera()));
        var chosen = PipeWireCameraFormats.select(offers, null, false);
        assertEquals("NV12 1280x720", chosen.offer().format() + " " + chosen.offer().width() + "x" + chosen.offer().height());
        var mjpeg = PipeWireCameraFormats.select(offers, CaptureMode.of(1920, 1080, 30, CameraPixelFormat.MJPEG), true);
        assertEquals(SpaPod.SUBTYPE_MJPG, mjpeg.subtype());
        var decoded = PipeWireCameraFormats.select(offers, CaptureMode.of(1920, 1080, 30), false);
        assertEquals(V4l2PixelFormat.MJPEG, decoded.offer().format(), "a picture session decodes Motion-JPEG");
        var yuyv = PipeWireCameraFormats.select(offers, CaptureMode.of(1280, 720, 30, CameraPixelFormat.YUV422), false);
        assertEquals(4, yuyv.format());
        assertThrows(CaptureException.Unsupported.class, () -> PipeWireCameraFormats.select(offers, CaptureMode.of(320, 240, 30), false));
        assertThrows(CaptureException.Unsupported.class, () -> PipeWireCameraFormats.select(List.of(), null, false));
    }

    @Test
    @DisplayName("the EnumFormat asking for one offer fixes the subtype, the format, the size and the rate")
    void enumFormatOfOffer() throws CaptureException.DeviceFailure {
        var offers = PipeWireCameraFormats.offers(List.of(libcamera(), v4l2Mjpeg()));
        var expected = Pod.format(SpaPod.PARAM_ENUM_FORMAT, SpaPod.SUBTYPE_RAW)
                .choice(SpaPod.KEY_VIDEO_FORMAT, SpaPod.CHOICE_ENUM, SpaPod.TYPE_ID, 4, 23, 23)
                .ints(SpaPod.KEY_VIDEO_SIZE, 0, 8, SpaPod.TYPE_RECTANGLE, 1280, 720)
                .ints(SpaPod.KEY_VIDEO_FRAMERATE, 0, 8, SpaPod.TYPE_FRACTION, 30, 1)
                .end().bytes();
        assertArrayEquals(expected, offers.getFirst().enumFormat());
        var mjpeg = offers.stream().filter(offer -> offer.subtype() == SpaPod.SUBTYPE_MJPG).findFirst().orElseThrow();
        var expectedMjpeg = Pod.format(SpaPod.PARAM_ENUM_FORMAT, SpaPod.SUBTYPE_MJPG)
                .ints(SpaPod.KEY_VIDEO_SIZE, 0, 8, SpaPod.TYPE_RECTANGLE, 1920, 1080)
                .ints(SpaPod.KEY_VIDEO_FRAMERATE, 0, 8, SpaPod.TYPE_FRACTION, 60, 1)
                .end().bytes();
        assertArrayEquals(expectedMjpeg, mjpeg.enumFormat());
    }

    @Test
    @DisplayName("every packed R'G'B' format maps to the V4L2 format of the byte order raw.h gives it, as the screen cast reads it")
    void rgbByteOrders() {
        for (var format = 7; format <= 14; format++) {
            var pixelFormat = PipeWireCameraFormats.pixelFormat(SpaPod.SUBTYPE_RAW, format, 1);
            assertEquals(PortalScreenSession.layout(format),
                    new RgbLayout(pixelFormat.lumaIndex(), pixelFormat.cbIndex(), pixelFormat.crIndex()), "spa format " + format);
        }
        assertEquals(V4l2PixelFormat.RGB24, PipeWireCameraFormats.pixelFormat(SpaPod.SUBTYPE_RAW, 15, 1));
        assertEquals(V4l2PixelFormat.BGR24, PipeWireCameraFormats.pixelFormat(SpaPod.SUBTYPE_RAW, 16, 1));
    }

    @Test
    @DisplayName("Y'CbCr formats map by plane layout; separate planes pick the multi-planar variant; unknown formats are left out")
    void yuvFormats() {
        assertEquals(V4l2PixelFormat.YUV420, PipeWireCameraFormats.pixelFormat(SpaPod.SUBTYPE_RAW, 2, 1));
        assertEquals(V4l2PixelFormat.YVU420, PipeWireCameraFormats.pixelFormat(SpaPod.SUBTYPE_RAW, 3, 1));
        assertEquals(V4l2PixelFormat.YUYV, PipeWireCameraFormats.pixelFormat(SpaPod.SUBTYPE_RAW, 4, 1));
        assertEquals(V4l2PixelFormat.UYVY, PipeWireCameraFormats.pixelFormat(SpaPod.SUBTYPE_RAW, 5, 1));
        assertEquals(V4l2PixelFormat.YVYU, PipeWireCameraFormats.pixelFormat(SpaPod.SUBTYPE_RAW, 19, 1));
        assertEquals(V4l2PixelFormat.VYUY, PipeWireCameraFormats.pixelFormat(SpaPod.SUBTYPE_RAW, 64, 1));
        assertEquals(V4l2PixelFormat.NV12, PipeWireCameraFormats.pixelFormat(SpaPod.SUBTYPE_RAW, 23, 1));
        assertEquals(V4l2PixelFormat.NV12M, PipeWireCameraFormats.pixelFormat(SpaPod.SUBTYPE_RAW, 23, 2));
        assertEquals(V4l2PixelFormat.YUV420M, PipeWireCameraFormats.pixelFormat(SpaPod.SUBTYPE_RAW, 2, 3));
        assertEquals(V4l2PixelFormat.NV16, PipeWireCameraFormats.pixelFormat(SpaPod.SUBTYPE_RAW, 51, 1));
        assertEquals(V4l2PixelFormat.NV61, PipeWireCameraFormats.pixelFormat(SpaPod.SUBTYPE_RAW, 60, 1));
        assertEquals(V4l2PixelFormat.NV24, PipeWireCameraFormats.pixelFormat(SpaPod.SUBTYPE_RAW, 52, 1));
        assertEquals(V4l2PixelFormat.YUV422P, PipeWireCameraFormats.pixelFormat(SpaPod.SUBTYPE_RAW, 18, 1));
        assertEquals(V4l2PixelFormat.GREY, PipeWireCameraFormats.pixelFormat(SpaPod.SUBTYPE_RAW, 25, 1));
        assertEquals(V4l2PixelFormat.Y16, PipeWireCameraFormats.pixelFormat(SpaPod.SUBTYPE_RAW, 27, 1));
        assertEquals(V4l2PixelFormat.Y16_BE, PipeWireCameraFormats.pixelFormat(SpaPod.SUBTYPE_RAW, 26, 1));
        assertEquals(V4l2PixelFormat.P010, PipeWireCameraFormats.pixelFormat(SpaPod.SUBTYPE_RAW, 62, 1));
        assertEquals(V4l2PixelFormat.MJPEG, PipeWireCameraFormats.pixelFormat(SpaPod.SUBTYPE_MJPG, 0, 1));
        assertEquals(V4l2PixelFormat.H264, PipeWireCameraFormats.pixelFormat(SpaPod.SUBTYPE_H264, 0, 1));
        assertEquals(V4l2PixelFormat.HEVC, PipeWireCameraFormats.pixelFormat(SpaPod.SUBTYPE_H265, 0, 1));
        assertNull(PipeWireCameraFormats.pixelFormat(SpaPod.SUBTYPE_RAW, 21, 1), "v210 is not read");
        assertNull(PipeWireCameraFormats.pixelFormat(SpaPod.SUBTYPE_RAW, 4, 2), "a packed format has no separate planes");
        assertNull(PipeWireCameraFormats.pixelFormat(0x2000D, 0, 1), "raw Bayer has no layout in its format");
    }

    @Test
    @DisplayName("the negotiated matrix and range are read; what is missing defaults to BT.601 limited, JPEG to full range")
    void colors() throws CaptureException.DeviceFailure {
        var tagged = SpaPod.readObject(Pod.format(SpaPod.PARAM_FORMAT, SpaPod.SUBTYPE_RAW)
                .id(PipeWireCameraFormats.KEY_COLOR_MATRIX, PipeWireCameraFormats.MATRIX_BT709)
                .id(PipeWireCameraFormats.KEY_COLOR_RANGE, PipeWireCameraFormats.RANGE_FULL).end().bytes());
        var color = PipeWireCameraFormats.color(tagged, V4l2PixelFormat.NV12);
        assertEquals(MatrixCoefficients.BT709, color.matrix());
        assertEquals(ColorRange.FULL, color.range());
        var untagged = PipeWireCameraFormats.color(Map.of(), V4l2PixelFormat.YUYV);
        assertEquals(MatrixCoefficients.BT601, untagged.matrix());
        assertEquals(ColorRange.LIMITED, untagged.range());
        assertEquals(ColorRange.FULL, PipeWireCameraFormats.color(Map.of(), V4l2PixelFormat.MJPEG).range());
    }

    @Test
    @DisplayName("camera nodes are Video/Source nodes in the Camera role, named, placed and matched to their V4L2 device")
    void nodeProperties() throws CaptureException.DeviceFailure {
        var libcamera = Map.of("media.class", "Video/Source", "media.role", "Camera", "node.name", "libcamera_input._base_soc_i2c0",
                "node.description", "imx219", "api.libcamera.location", "back", "object.path", "libcamera:/base/soc/i2c0");
        assertTrue(PipeWireCameraFormats.isCamera(libcamera));
        assertEquals("imx219", PipeWireCameraFormats.name(libcamera));
        assertEquals(CameraPosition.BACK, PipeWireCameraFormats.position(libcamera));
        assertNull(PipeWireCameraFormats.v4l2Path(libcamera));
        var v4l2 = Map.of("media.class", "Video/Source", "media.role", "Camera", "node.name", "v4l2_input.pci-0000_00_14.0",
                "node.nick", "Integrated Camera", "object.path", "v4l2:/dev/video0");
        assertEquals("/dev/video0", PipeWireCameraFormats.v4l2Path(v4l2));
        assertEquals("Integrated Camera", PipeWireCameraFormats.name(v4l2));
        assertEquals(CameraPosition.UNKNOWN, PipeWireCameraFormats.position(v4l2));
        assertTrue(PipeWireCameras.listed("/dev/video0", Set.of("/dev/video0")));
        assertFalse(PipeWireCameras.listed(null, Set.of("/dev/video0")));
        var screenCast = Map.of("media.class", "Video/Source", "node.name", "xdpw_stream");
        assertFalse(PipeWireCameraFormats.isCamera(screenCast), "a screen cast is no camera");
        var camera = PipeWireCameras.camera(new PipeWireGraph.Node(57, libcamera, 0700), List.of(libcamera()));
        assertEquals("pipewire:libcamera_input._base_soc_i2c0", camera.id());
        assertEquals(CameraPosition.BACK, camera.position());
        assertEquals(4, camera.modes().size());
    }

    @Test
    @DisplayName("sizes leaving the pod raise Malformed, and random corruption raises nothing else")
    void malformed() {
        var bytes = libcamera();
        var oversized = bytes.clone();
        ByteBuffer.wrap(oversized).order(ByteOrder.nativeOrder()).putInt(0, bytes.length);
        assertThrows(CaptureException.DeviceFailure.class, () -> SpaPod.readObject(oversized));
        var choice = bytes.clone();
        ByteBuffer.wrap(choice).order(ByteOrder.nativeOrder()).putInt(88, 0);
        assertThrows(CaptureException.DeviceFailure.class, () -> SpaPod.readObject(choice), "a choice of zero-byte values");
        assertThrows(CaptureException.DeviceFailure.class, () -> SpaPod.readObject(new byte[4]));
        var random = new SplittableRandom(11);
        for (var round = 0; round < 20_000; round++) {
            var corrupted = (round % 2 == 0 ? libcamera() : v4l2Yuyv()).clone();
            for (var flips = 1 + random.nextInt(4); flips > 0; flips--) {
                corrupted[random.nextInt(corrupted.length)] = (byte) random.nextInt(256);
            }
            try {
                PipeWireCameraFormats.offers(List.of(corrupted));
            } catch (CaptureException.DeviceFailure expected) {
                // the only failure a corrupted pod may raise
            }
        }
    }
}
