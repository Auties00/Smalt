package com.github.auties00.smalt.capture.internal.linux;

import com.github.auties00.smalt.capture.CameraControl;
import com.github.auties00.smalt.capture.CameraControls;
import com.github.auties00.smalt.capture.exception.CaptureException;
import com.github.auties00.smalt.capture.internal.NativeCameraControls;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Maps the {@code PropInfo} and {@code Props} parameters of simulated PipeWire camera nodes, laid out by hand as
 * PipeWire's {@code v4l2} and {@code libcamera} plugins publish them, onto {@link CameraControls}, and records every
 * {@code Props} object set on the node.
 */
@DisplayName("PipeWire camera controls")
class PipeWireCameraControlsTest {
    /**
     * A camera node with fixed parameters.
     */
    private static final class FakeNode implements PipeWireCameraControls.Node {
        final List<byte[]> infos = new ArrayList<>();
        final List<byte[]> props = new ArrayList<>();
        final List<String> writes = new ArrayList<>();
        boolean writable = true;

        FakeNode info(byte[] info) {
            infos.add(info);
            return this;
        }

        @Override
        public List<byte[]> params(int id) {
            return switch (id) {
                case PropPods.PARAM_PROP_INFO -> List.copyOf(infos);
                case PropPods.PARAM_PROPS -> List.copyOf(props);
                default -> List.of();
            };
        }

        @Override
        public void setProps(byte[] pod) throws CaptureException.DeviceFailure {
            var values = SpaPod.readProps(pod);
            assertEquals(1, values.size(), "one control per Props object");
            var entry = values.entrySet().iterator().next();
            var value = entry.getValue();
            var text = switch (value.type()) {
                case SpaPod.TYPE_BOOL -> "bool " + (value.fixed()[0] != 0);
                case SpaPod.TYPE_FLOAT -> "float " + Float.intBitsToFloat(value.fixed()[0]);
                default -> "int " + value.fixed()[0];
            };
            writes.add(Integer.toHexString(entry.getKey()) + "=" + text);
        }

        @Override
        public boolean writable() {
            return writable;
        }
    }

    private static final Map<String, String> V4L2_NODE = Map.of("api.v4l2.path", "/dev/video0", "media.class", "Video/Source");

    private static final Map<String, String> LIBCAMERA_NODE = Map.of("api.libcamera.location", "front", "media.class",
            "Video/Source");

    private static int custom(int cid) {
        return PropPods.CUSTOM + cid;
    }

    private static String hex(int property) {
        return Integer.toHexString(property);
    }

    /**
     * The node PipeWire 1.0.5 publishes for the UVC webcam of {@code V4l2ControlsTest}: the device's own properties,
     * the picture controls under their video properties and the other controls under their custom ids.
     */
    private static FakeNode webcam() {
        return new FakeNode()
                .info(PropPods.stringInfo(PropPods.DEVICE, "The V4L2 device", "/dev/video0"))
                .info(PropPods.stringInfo(PropPods.DEVICE_NAME, "The V4L2 device name", "Webcam"))
                .info(PropPods.intInfo(PropPods.DEVICE_FD, "The V4L2 fd", -1))
                .info(PropPods.integer(PropPods.BRIGHTNESS, "Brightness", 0, -64, 64, 1))
                .info(PropPods.integer(PropPods.CONTRAST, "Contrast", 32, 0, 95, 1))
                .info(PropPods.integer(PropPods.GAIN, "Gain", 0, 0, 100, 1))
                .info(PropPods.integer(custom(V4l2.CID_WHITE_BALANCE_TEMPERATURE), "White Balance Temperature", 4600, 2800,
                        6500, 10))
                .info(PropPods.bool(custom(V4l2.CID_AUTO_WHITE_BALANCE), "White Balance, Automatic", true))
                .info(PropPods.menu(custom(V4l2.CID_POWER_LINE_FREQUENCY), "Power Line Frequency", V4l2.PLF_60HZ,
                        Map.of(0, "Disabled", 1, "50 Hz", 2, "60 Hz", 3, "Auto")))
                .info(PropPods.menu(custom(V4l2.CID_EXPOSURE_AUTO), "Auto Exposure", V4l2.EXPOSURE_APERTURE_PRIORITY,
                        Map.of(V4l2.EXPOSURE_MANUAL, "Manual Mode", V4l2.EXPOSURE_APERTURE_PRIORITY, "Aperture Priority Mode")))
                .info(PropPods.integer(custom(V4l2.CID_EXPOSURE_ABSOLUTE), "Exposure Time, Absolute", 166, 3, 2047, 1))
                .info(PropPods.integer(custom(V4l2.CID_FOCUS_ABSOLUTE), "Focus, Absolute", 0, 0, 250, 5))
                .info(PropPods.bool(custom(V4l2.CID_FOCUS_AUTO), "Focus, Automatic Continuous", true))
                .info(PropPods.integer(custom(V4l2.CID_ZOOM_ABSOLUTE), "Zoom, Absolute", 100, 100, 500, 1))
                .info(PropPods.integer(custom(V4l2.CID_PAN_ABSOLUTE), "Pan, Absolute", 0, -36000, 36000, 3600));
    }

    private static CameraControls.Capability cap(CameraControls controls, CameraControl control) {
        return controls.capability(control).orElseThrow(() -> new AssertionError(control + " is missing"));
    }

    private static List<CameraControl> listed(CameraControls controls) {
        return controls.capabilities().stream().map(CameraControls.Capability::control).toList();
    }

    @Nested
    @DisplayName("a node of the v4l2 plugin")
    class V4l2Node {
        @Test
        @DisplayName("offers the controls of its driver, in the units and with the automatic modes of the V4L2 backend")
        void capabilities() throws CaptureException {
            var controls = PipeWireCameraControls.query(webcam(), V4L2_NODE, "1.0.5");
            assertEquals(List.of(CameraControl.BRIGHTNESS, CameraControl.CONTRAST, CameraControl.GAIN,
                    CameraControl.WHITE_BALANCE, CameraControl.POWER_LINE_FREQUENCY, CameraControl.EXPOSURE, CameraControl.FOCUS,
                    CameraControl.ZOOM, CameraControl.PAN), listed(controls));
            assertEquals(new CameraControls.Capability(CameraControl.BRIGHTNESS,
                    Optional.of(new CameraControls.Range(-64, 64, 1, 0, List.of())), false), cap(controls, CameraControl.BRIGHTNESS));
            assertEquals(new CameraControls.Capability(CameraControl.WHITE_BALANCE,
                    Optional.of(new CameraControls.Range(2800, 6500, 10, 4600, List.of())), true),
                    cap(controls, CameraControl.WHITE_BALANCE));
            assertEquals(new CameraControls.Capability(CameraControl.EXPOSURE,
                    Optional.of(new CameraControls.Range(300, 204_700, 100, 16_600, List.of())), true),
                    cap(controls, CameraControl.EXPOSURE));
            assertEquals(new CameraControls.Capability(CameraControl.POWER_LINE_FREQUENCY,
                    Optional.of(new CameraControls.Range(0, 60, 0, 60, List.of(0L, 50L, 60L))), true),
                    cap(controls, CameraControl.POWER_LINE_FREQUENCY));
            assertFalse(cap(controls, CameraControl.GAIN).automatic());
            assertTrue(cap(controls, CameraControl.FOCUS).automatic());
            assertEquals(new CameraControls.Range(-36000, 36000, 3600, 0, List.of()),
                    cap(controls, CameraControl.PAN).range().orElseThrow());
        }

        @Test
        @DisplayName("reads the values the node reports, converted as the V4L2 backend converts them")
        void reads() throws CaptureException {
            var node = webcam();
            var controls = PipeWireCameraControls.query(node, V4L2_NODE, "1.0.5");
            node.props.add(PropPods.props(PropPods.BRIGHTNESS, -3, custom(V4l2.CID_EXPOSURE_AUTO), V4l2.EXPOSURE_APERTURE_PRIORITY,
                    custom(V4l2.CID_EXPOSURE_ABSOLUTE), 166, custom(V4l2.CID_POWER_LINE_FREQUENCY), V4l2.PLF_50HZ,
                    custom(V4l2.CID_AUTO_WHITE_BALANCE), true, custom(V4l2.CID_WHITE_BALANCE_TEMPERATURE), 4600));
            assertEquals(new CameraControls.State(OptionalLong.of(-3), false), controls.get(CameraControl.BRIGHTNESS));
            assertEquals(new CameraControls.State(OptionalLong.of(16_600), true), controls.get(CameraControl.EXPOSURE));
            assertEquals(new CameraControls.State(OptionalLong.of(50), false), controls.get(CameraControl.POWER_LINE_FREQUENCY));
            assertEquals(new CameraControls.State(OptionalLong.of(4600), true), controls.get(CameraControl.WHITE_BALANCE));
        }

        @Test
        @DisplayName("a control the node reports no value of cannot be read")
        void unreported() throws CaptureException {
            var controls = PipeWireCameraControls.query(webcam(), V4L2_NODE, "1.0.5");
            assertThrows(CaptureException.DeviceFailure.class, () -> controls.get(CameraControl.CONTRAST));
        }

        @Test
        @DisplayName("a manual value leaves the automatic mode first, then sets the value under the node's property")
        void writes() throws CaptureException {
            var node = webcam();
            var controls = PipeWireCameraControls.query(node, V4L2_NODE, "1.0.5");
            controls.set(CameraControl.EXPOSURE, 10_000);
            controls.set(CameraControl.WHITE_BALANCE, 3200);
            controls.set(CameraControl.POWER_LINE_FREQUENCY, 50);
            controls.set(CameraControl.BRIGHTNESS, -3);
            controls.setAutomatic(CameraControl.FOCUS, true);
            assertEquals(List.of(
                    hex(custom(V4l2.CID_EXPOSURE_AUTO)) + "=int " + V4l2.EXPOSURE_MANUAL,
                    hex(custom(V4l2.CID_EXPOSURE_ABSOLUTE)) + "=int 100",
                    hex(custom(V4l2.CID_AUTO_WHITE_BALANCE)) + "=bool false",
                    hex(custom(V4l2.CID_WHITE_BALANCE_TEMPERATURE)) + "=int 3200",
                    hex(custom(V4l2.CID_POWER_LINE_FREQUENCY)) + "=int " + V4l2.PLF_50HZ,
                    hex(PropPods.BRIGHTNESS) + "=int -3",
                    hex(custom(V4l2.CID_FOCUS_AUTO)) + "=bool true"), node.writes);
        }

        @Test
        @DisplayName("without write permission the controls are listed and read, and every change throws Unsupported")
        void readOnly() throws CaptureException {
            var node = webcam();
            node.writable = false;
            var controls = PipeWireCameraControls.query(node, V4L2_NODE, "1.0.5");
            assertEquals(listed(PipeWireCameraControls.query(webcam(), V4L2_NODE, "1.0.5")), listed(controls));
            node.props.add(PropPods.props(PropPods.BRIGHTNESS, 7));
            assertEquals(new CameraControls.State(OptionalLong.of(7), false), controls.get(CameraControl.BRIGHTNESS));
            assertThrows(CaptureException.Unsupported.class, () -> controls.set(CameraControl.BRIGHTNESS, 1));
            assertThrows(CaptureException.Unsupported.class, () -> controls.setAutomatic(CameraControl.FOCUS, false));
            assertThrows(CaptureException.Unsupported.class, () -> controls.set(CameraControl.EXPOSURE, 10_000));
            assertEquals(List.of(), node.writes);
        }

        @Test
        @DisplayName("SPA_PROP_exposure is the absolute exposure from PipeWire 1.4.8 on, and its custom twin tells it apart")
        void exposure() throws CaptureException {
            var range = Optional.of(new CameraControls.Range(100, 500_000, 100, 25_000, List.of()));
            var absolute = PropPods.integer(PropPods.EXPOSURE, "Exposure Time, Absolute", 250, 1, 5000, 1);
            for (var version : List.of("1.4.8", "1.4.10", "1.6.0", "2.0")) {
                var controls = PipeWireCameraControls.query(new FakeNode().info(absolute), V4L2_NODE, version);
                assertEquals(new CameraControls.Capability(CameraControl.EXPOSURE, range, false),
                        cap(controls, CameraControl.EXPOSURE), version);
            }
            for (var version : Arrays.asList("1.4.7", "1.0.5", "0.3.48", "unknown", null)) {
                var controls = PipeWireCameraControls.query(new FakeNode().info(absolute), V4L2_NODE, version);
                assertFalse(controls.capability(CameraControl.EXPOSURE).isPresent(), "V4L2_CID_EXPOSURE before 1.4.8: " + version);
            }

            var older = new FakeNode()
                    .info(PropPods.integer(PropPods.EXPOSURE, "Exposure", 50, 0, 255, 1))
                    .info(PropPods.integer(custom(V4l2.CID_EXPOSURE_ABSOLUTE), "Exposure Time, Absolute", 250, 1, 5000, 1));
            var controls = PipeWireCameraControls.query(older, V4L2_NODE, "1.4.8");
            assertEquals(range, cap(controls, CameraControl.EXPOSURE).range());
            controls.set(CameraControl.EXPOSURE, 1000);
            assertEquals(List.of(hex(custom(V4l2.CID_EXPOSURE_ABSOLUTE)) + "=int 10"), older.writes);

            var newer = new FakeNode()
                    .info(PropPods.integer(PropPods.EXPOSURE, "Exposure Time, Absolute", 250, 1, 5000, 1))
                    .info(PropPods.integer(custom(V4l2.CID_EXPOSURE), "Exposure", 50, 0, 255, 1));
            controls = PipeWireCameraControls.query(newer, V4L2_NODE, "1.0.5");
            assertEquals(range, cap(controls, CameraControl.EXPOSURE).range());
            controls.set(CameraControl.EXPOSURE, 1000);
            assertEquals(List.of(hex(PropPods.EXPOSURE) + "=int 10"), newer.writes);
        }
    }

    @Nested
    @DisplayName("a node of another plugin")
    class LibcameraNode {
        /**
         * The node the {@code libcamera} plugin publishes for a sensor with the controls of libcamera's ISPs.
         */
        private static FakeNode sensor() {
            return new FakeNode()
                    .info(PropPods.floatRange(PropPods.BRIGHTNESS, "Brightness", 0f, -1f, 1f))
                    .info(PropPods.floatRange(PropPods.CONTRAST, "Contrast", 1f, 0f, 32f))
                    .info(PropPods.floatRange(PropPods.SATURATION, "Saturation", 1f, 0f, 32f))
                    .info(PropPods.floatRange(PropPods.SHARPNESS, "Sharpness", 1f, 0f, 16f))
                    .info(PropPods.intRange(PropPods.EXPOSURE, "ExposureTime", 20_000, 13, 66_666))
                    .info(PropPods.floatRange(PropPods.GAIN, "AnalogueGain", 1f, 1f, 16f))
                    .info(PropPods.bool(custom(1), "AeEnable", false))
                    .info(PropPods.intRange(custom(23), "ColourTemperature", 5000, 2000, 10_000));
        }

        @Test
        @DisplayName("offers its picture controls, a fractional one in thousandths, and leaves exposure and gain out")
        void capabilities() throws CaptureException {
            var controls = PipeWireCameraControls.query(sensor(), LIBCAMERA_NODE, "1.4.8");
            assertEquals(List.of(CameraControl.BRIGHTNESS, CameraControl.CONTRAST, CameraControl.SATURATION,
                    CameraControl.SHARPNESS), listed(controls));
            assertEquals(new CameraControls.Capability(CameraControl.BRIGHTNESS,
                    Optional.of(new CameraControls.Range(-1000, 1000, 1, 0, List.of())), false), cap(controls, CameraControl.BRIGHTNESS));
            assertEquals(new CameraControls.Range(0, 32_000, 1, 1000, List.of()), cap(controls, CameraControl.CONTRAST).range().orElseThrow());
        }

        @Test
        @DisplayName("an integer picture control keeps the node's units")
        void integer() throws CaptureException {
            var node = new FakeNode().info(PropPods.intRange(PropPods.HUE, "Hue", 0, -180, 180));
            var controls = PipeWireCameraControls.query(node, LIBCAMERA_NODE, null);
            assertEquals(new CameraControls.Range(-180, 180, 1, 0, List.of()), cap(controls, CameraControl.HUE).range().orElseThrow());
            controls.set(CameraControl.HUE, -90);
            assertEquals(List.of(hex(PropPods.HUE) + "=int -90"), node.writes);
            node.props.add(PropPods.props(PropPods.HUE, -90));
            assertEquals(new CameraControls.State(OptionalLong.of(-90), false), controls.get(CameraControl.HUE));
        }

        @Test
        @DisplayName("a value the node does not report reads as unknown, and a change sets the fraction")
        void values() throws CaptureException {
            var node = sensor();
            var controls = PipeWireCameraControls.query(node, LIBCAMERA_NODE, "1.4.8");
            assertEquals(new CameraControls.State(OptionalLong.empty(), false), controls.get(CameraControl.BRIGHTNESS));
            controls.set(CameraControl.BRIGHTNESS, 250);
            controls.set(CameraControl.CONTRAST, 1500);
            assertEquals(List.of(hex(PropPods.BRIGHTNESS) + "=float 0.25", hex(PropPods.CONTRAST) + "=float 1.5"), node.writes);
            node.props.add(PropPods.props(PropPods.BRIGHTNESS, 0.25f));
            assertEquals(new CameraControls.State(OptionalLong.of(250), false), controls.get(CameraControl.BRIGHTNESS));
            assertThrows(CaptureException.Unsupported.class, () -> controls.setAutomatic(CameraControl.BRIGHTNESS, true));
            assertThrows(IllegalArgumentException.class, () -> controls.set(CameraControl.BRIGHTNESS, 1001));
        }

        @Test
        @DisplayName("without write permission a change throws Unsupported")
        void readOnly() throws CaptureException {
            var node = sensor();
            node.writable = false;
            var controls = PipeWireCameraControls.query(node, LIBCAMERA_NODE, "1.4.8");
            assertEquals(4, controls.capabilities().size());
            assertThrows(CaptureException.Unsupported.class, () -> controls.set(CameraControl.BRIGHTNESS, 0));
            assertEquals(List.of(), node.writes);
        }
    }

    @Test
    @DisplayName("versions compare number by number, and an unreadable one reaches nothing")
    void versions() {
        var since = new int[]{1, 4, 8};
        for (var version : List.of("1.4.8", "1.4.9", "1.4.10", "1.5.0", "1.10.0", "2", "1.4.8-rc1", "1.4.8.1")) {
            assertTrue(PipeWireCameraControls.atLeast(version, since), version);
        }
        for (var version : Arrays.asList("1.4.7", "1.4", "1.0.5", "0.3.48", "", "x.4.8", null)) {
            assertFalse(PipeWireCameraControls.atLeast(version, since), String.valueOf(version));
        }
    }

    @Test
    @DisplayName("a node that cannot list its controls fails the query, and a closed set of controls refuses every call")
    void failures() throws CaptureException {
        var failing = new PipeWireCameraControls.Node() {
            @Override
            public List<byte[]> params(int id) throws CaptureException {
                throw new CaptureException.DeviceFailure("pw_node_enum_params", "the node fails");
            }

            @Override
            public void setProps(byte[] props) {
                throw new AssertionError();
            }

            @Override
            public boolean writable() {
                return true;
            }
        };
        assertThrows(CaptureException.DeviceFailure.class, () -> PipeWireCameraControls.query(failing, V4L2_NODE, "1.0.5"));
        NativeCameraControls controls = PipeWireCameraControls.query(webcam(), V4L2_NODE, "1.0.5");
        controls.close();
        assertThrows(IllegalStateException.class, () -> controls.set(CameraControl.BRIGHTNESS, 0));
        assertEquals(9, controls.capabilities().size());
    }
}
