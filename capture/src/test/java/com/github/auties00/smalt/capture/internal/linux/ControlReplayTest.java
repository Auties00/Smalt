package com.github.auties00.smalt.capture.internal.linux;

import com.github.auties00.smalt.capture.CameraControl;
import com.github.auties00.smalt.capture.CameraControls;
import com.github.auties00.smalt.capture.exception.CaptureException;
import com.github.auties00.smalt.testkit.harness.Case;
import com.github.auties00.smalt.testkit.harness.CaseRun;
import com.github.auties00.smalt.testkit.harness.Check;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.TestFactory;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.stream.Stream;

/**
 * Sets every control of a replayed camera to every kind of value and reads what its driver then holds: the control that
 * was asked for has the value, in the unit of the driver, and every other one is as it was.
 */
@Tag("harness")
@Tag("harness-replay")
@DisplayName("Camera controls, each against all others")
class ControlReplayTest {
    /** The controls of linux/v4l2-controls.h, with the values a common USB camera has (UVC 1.5, section 4.2.2). */
    private enum Control {
        BRIGHTNESS(0x980900, 0x20001, -64, 64, 1, 3, 1, 0),
        CONTRAST(0x980901, 0x20002, 0, 95, 1, 32, 1, 0),
        SATURATION(0x980902, 0x20003, 0, 128, 2, 64, 1, 0),
        HUE(0x980903, 0x20004, -2000, 2000, 10, 50, 1, 0),
        GAMMA(0x980910, 0x20005, 72, 500, 1, 100, 1, 0),
        GAIN(0x980913, 0x20007, 0, 100, 1, 7, 1, 0x980912),
        SHARPNESS(0x98091B, 0x20008, 0, 6, 1, 2, 1, 0),
        BACKLIGHT_COMPENSATION(0x98091C, 0, 0, 3, 1, 1, 1, 0),
        WHITE_BALANCE(0x98091A, 0, 2800, 6500, 10, 4600, 1, 0x98090C),
        // in units of 100 us
        EXPOSURE(0x9A0902, 0, 3, 2047, 1, 166, 100, 0x9A0901),
        FOCUS(0x9A090A, 0, 0, 1023, 5, 60, 1, 0x9A090C),
        ZOOM(0x9A090D, 0, 100, 500, 1, 110, 1, 0),
        PAN(0x9A0908, 0, -36_000, 36_000, 3600, 3600, 1, 0),
        TILT(0x9A0909, 0, -72_000, 72_000, 3600, 7200, 1, 0),
        IRIS(0x9A0911, 0, 1, 40, 1, 11, 1, 0);

        private final int id;
        /** The video property of spa/param/props.h it has, or 0 for the one its number makes. */
        private final int property;
        private final int minimum;
        private final int maximum;
        private final int step;
        private final int initial;
        private final int unit;
        private final int automatic;

        Control(int id, int property, int minimum, int maximum, int step, int initial, int unit, int automatic) {
            this.id = id;
            this.property = property;
            this.minimum = minimum;
            this.maximum = maximum;
            this.step = step;
            this.initial = initial;
            this.unit = unit;
            this.automatic = automatic;
        }

        private CameraControl asked() {
            return CameraControl.valueOf(name());
        }
    }

    private static final int POWER_LINE = 0x980918;

    private static final int EXPOSURE_AUTO = 0x9A0901;

    /** {@code SPA_PROP_START_CUSTOM}: the plugin adds the number of the control. */
    private static final int CUSTOM = 0x1000000;

    /** What the driver holds. */
    private static final class Kernel {
        private final Map<Integer, Integer> values = new TreeMap<>();

        private Kernel() {
            for (var control : Control.values()) {
                values.put(control.id, control.initial);
                if (control.automatic != 0) {
                    // the menu of the exposure: 3 is aperture priority, 1 is manual
                    values.put(control.automatic, control.automatic == EXPOSURE_AUTO ? 3 : 1);
                }
            }
            values.put(POWER_LINE, 1);
        }
    }

    /** The driver as its device node shows it. */
    private record Direct(Kernel kernel) implements V4l2Controls.Driver {
        // V4L2_CTRL_TYPE_INTEGER, _BOOLEAN and _MENU of linux/videodev2.h
        @Override
        public V4l2Controls.Description describe(int id) {
            for (var control : Control.values()) {
                if (control.id == id) {
                    return new V4l2Controls.Description(id, 1, control.minimum, control.maximum, control.step, control.initial, false);
                }
                if (control.automatic == id && id != 0) {
                    return id == EXPOSURE_AUTO ? new V4l2Controls.Description(id, 3, 0, 3, 1, 3, false) : new V4l2Controls.Description(
                            id, 2, 0, 1, 1, 1, false);
                }
            }
            return id == POWER_LINE ? new V4l2Controls.Description(id, 3, 0, 2, 1, 1, false) : null;
        }

        @Override
        public boolean menuHas(V4l2Controls.Description menu, int index) {
            return menu.id() == EXPOSURE_AUTO ? index == 1 || index == 3 : index >= 0 && index <= 2;
        }

        @Override
        public int get(int id) {
            return kernel.values.get(id);
        }

        @Override
        public void set(int id, int value) {
            kernel.values.put(id, value);
        }
    }

    /** The driver behind the node of PipeWire's v4l2 plugin. */
    private record Plugin(Kernel kernel, boolean exposure) implements PipeWireCameraControls.Node {
        /** Since 1.4.8 the plugin gives the absolute exposure the property of its own, {@code SPA_PROP_exposure}. */
        private int property(int id) {
            if (exposure && id == Control.EXPOSURE.id) {
                return 0x20006;
            }
            for (var control : Control.values()) {
                if (control.id == id && control.property != 0) {
                    return control.property;
                }
            }
            return CUSTOM + id;
        }

        @Override
        public List<byte[]> params(int id) {
            if (id == PropPods.PARAM_PROPS) {
                var values = new ArrayList<Object>();
                kernel.values.forEach((control, value) -> {
                    values.add(property(control));
                    values.add(booleans().contains(control) ? value != 0 : value);
                });
                return List.of(PropPods.props(values.toArray()));
            }
            var pods = new ArrayList<byte[]>();
            for (var control : Control.values()) {
                pods.add(PropPods.integer(property(control.id), control.name(), control.initial, control.minimum, control.maximum,
                        control.step));
            }
            booleans().forEach(control -> pods.add(PropPods.bool(property(control), "automatic", true)));
            pods.add(PropPods.menu(property(EXPOSURE_AUTO), "Auto Exposure", 3, Map.of(1, "Manual Mode", 3, "Aperture Priority Mode")));
            pods.add(PropPods.menu(property(POWER_LINE), "Power Line Frequency", 1, Map.of(0, "Disabled", 1, "50 Hz", 2, "60 Hz")));
            return pods;
        }

        private static List<Integer> booleans() {
            return Stream.of(Control.values()).map(control -> control.automatic).filter(id -> id != 0 && id != EXPOSURE_AUTO).toList();
        }

        /** Reads the object by hand, from spa/pod/pod.h: a size and a type, the object's own, then a key, flags and a pod each. */
        @Override
        public void setProps(byte[] pod) throws CaptureException {
            var buffer = ByteBuffer.wrap(pod).order(ByteOrder.nativeOrder());
            if (buffer.getInt(0) != pod.length - 8 || buffer.getInt(4) != PropPods.OBJECT || buffer.getInt(8) != PropPods.OBJECT_PROPS) {
                throw new CaptureException.DeviceFailure("set-param", "no object of properties of " + pod.length + " bytes");
            }
            for (var at = 16; at < pod.length; ) {
                var property = buffer.getInt(at);
                var size = buffer.getInt(at + 8);
                var type = buffer.getInt(at + 12);
                if (size != 4 || type != PropPods.INT && type != PropPods.BOOL) {
                    throw new CaptureException.DeviceFailure("set-param", "a value of type " + type + " and " + size + " bytes");
                }
                var known = kernel.values.keySet().stream().filter(id -> property(id) == property).findFirst();
                if (known.isEmpty()) {
                    throw new CaptureException.DeviceFailure("set-param", "no property " + Integer.toHexString(property));
                }
                kernel.values.put(known.get(), buffer.getInt(at + 16));
                at += 24;
            }
        }

        @Override
        public boolean writable() {
            return true;
        }
    }

    private interface Opening {
        CameraControls open(Kernel kernel) throws CaptureException;
    }

    @TestFactory
    @DisplayName("the control that is set has the value in the driver, and no other one moves")
    Stream<DynamicTest> each() throws Exception {
        var openings = Map.<String, Opening>of("linux/v4l2", kernel -> V4l2Controls.query(new Direct(kernel)), "linux/pipewire-v4l2",
                kernel -> PipeWireCameraControls.query(new Plugin(kernel, true), Map.of("api.v4l2.path", "/dev/video0"), "1.4.8"),
                "linux/pipewire-v4l2-old", kernel -> PipeWireCameraControls.query(new Plugin(kernel, false), Map.of("api.v4l2.path",
                        "/dev/video0"), "1.0.5"));
        var cases = new ArrayList<Case<Map.Entry<Opening, Control>>>();
        openings.forEach((name, opening) -> {
            for (var control : Control.values()) {
                cases.add(new Case<>(name, control.name().toLowerCase(java.util.Locale.ROOT), Map.entry(opening, control)));
            }
        });
        return Check.of(ControlReplayTest.class).cases("control-each", cases, (input, run) -> each(input.getKey(), input.getValue(), run));
    }

    private static void each(Opening opening, Control control, CaseRun run) throws Exception {
        var kernel = new Kernel();
        var controls = opening.open(kernel);
        var capability = controls.capabilities().stream().filter(some -> some.control() == control.asked()).findFirst();
        run.expect("offered", capability.isPresent(), "the camera has " + control + ", and Smalt does not offer it");
        if (capability.isEmpty()) {
            return;
        }
        var range = capability.get().range().orElseThrow();
        run.expect("range", range.minimum() == (long) control.minimum * control.unit && range.maximum() == (long) control.maximum * control.unit
                && range.step() == (long) control.step * control.unit && range.defaultValue() == (long) control.initial * control.unit, range
                + " for " + control.minimum + " to " + control.maximum + " by " + control.step + ", usually " + control.initial);
        run.expect("automatic-offered", capability.get().automatic() == (control.automatic != 0), control + " has an automatic mode: "
                + capability.get().automatic());
        var middle = control.minimum + (control.maximum - control.minimum) / control.step / 3 * control.step;
        for (var value : new TreeSet<>(List.of(control.minimum, control.minimum + control.step, middle, control.maximum - control.step, control
                .maximum))) {
            var before = new TreeMap<>(kernel.values);
            controls.set(control.asked(), (long) value * control.unit);
            before.put(control.id, value);
            if (control.automatic != 0) {
                before.put(control.automatic, control.automatic == EXPOSURE_AUTO ? 1 : 0);
            }
            run.expect("driver", kernel.values.equals(before), control + " set to " + value + ": the driver holds " + changes(before,
                    kernel.values));
            var state = controls.get(control.asked());
            run.expect("read-back", state.value().orElse(Long.MIN_VALUE) == (long) value * control.unit && !state.automatic(), control
                    + " set to " + value + " reads " + state);
        }
        if (control.automatic != 0) {
            for (var on : List.of(true, false)) {
                var before = new TreeMap<>(kernel.values);
                controls.setAutomatic(control.asked(), on);
                before.put(control.automatic, control.automatic == EXPOSURE_AUTO ? on ? 3 : 1 : on ? 1 : 0);
                run.expect("driver-automatic", kernel.values.equals(before), control + " automatic " + on + ": the driver holds " + changes(
                        before, kernel.values));
                run.expect("read-automatic", controls.get(control.asked()).automatic() == on, control + " automatic " + on + " reads "
                        + controls.get(control.asked()));
            }
        }
        for (var other : Control.values()) {
            if (other != control) {
                var state = controls.get(other.asked());
                run.expect("others", state.value().orElse(Long.MIN_VALUE) == (long) kernel.values.get(other.id) * other.unit, other
                        + " reads " + state + " where the driver holds " + kernel.values.get(other.id));
            }
        }
        var line = controls.get(CameraControl.POWER_LINE_FREQUENCY);
        run.expect("others", line.value().orElse(-1) == 50, "the mains frequency reads " + line + " for the entry of 50 Hz");
    }

    /** A node of PipeWire's libcamera plugin, whose controls are fractions (spa/plugins/libcamera/libcamera-source.cpp). */
    private static final class Fractions implements PipeWireCameraControls.Node {
        /** The video properties of spa/param/props.h, each with a value and a range of its own. */
        private static final Map<CameraControl, Integer> PROPERTIES = Map.of(CameraControl.BRIGHTNESS, 0x20001, CameraControl.CONTRAST, 0x20002,
                CameraControl.SATURATION, 0x20003, CameraControl.HUE, 0x20004, CameraControl.GAMMA, 0x20005, CameraControl.SHARPNESS, 0x20008);

        private final Map<Integer, Float> values = new TreeMap<>();

        private Fractions() {
            PROPERTIES.values().forEach(property -> values.put(property, (property & 0xF) / 8f));
        }

        @Override
        public List<byte[]> params(int id) {
            if (id == PropPods.PARAM_PROPS) {
                var listed = new ArrayList<Object>();
                values.forEach((property, value) -> {
                    listed.add(property);
                    listed.add(value);
                });
                return List.of(PropPods.props(listed.toArray()));
            }
            return values.keySet().stream().map(property -> PropPods.floatRange(property, "a fraction", (property & 0xF) / 8f, -(property & 0xF),
                    2f * (property & 0xF))).toList();
        }

        @Override
        public void setProps(byte[] pod) throws CaptureException {
            var buffer = ByteBuffer.wrap(pod).order(ByteOrder.nativeOrder());
            if (pod.length != 40 || buffer.getInt(0) != 32 || buffer.getInt(8) != PropPods.OBJECT_PROPS || buffer.getInt(24) != 4 || buffer.getInt(28)
                    != PropPods.FLOAT || !values.containsKey(buffer.getInt(16))) {
                throw new CaptureException.DeviceFailure("set-param", "no object of one fraction");
            }
            values.put(buffer.getInt(16), buffer.getFloat(32));
        }

        @Override
        public boolean writable() {
            return true;
        }
    }

    @TestFactory
    @DisplayName("a control that is a fraction has the thousandths that were set, and no other one moves")
    Stream<DynamicTest> fractions() throws Exception {
        return Check.of(ControlReplayTest.class).cases("control-each", Fractions.PROPERTIES.keySet().stream().sorted().map(control -> new Case<>(
                "linux/pipewire-libcamera", control.name().toLowerCase(java.util.Locale.ROOT), control)).toList(), (control, run) -> {
            var node = new Fractions();
            var controls = PipeWireCameraControls.query(node, Map.of(), "1.4.8");
            run.expect("offered", controls.capabilities().size() == Fractions.PROPERTIES.size(), "Smalt offers " + controls.capabilities());
            var property = Fractions.PROPERTIES.get(control);
            var unit = property & 0xF;
            var range = controls.capabilities().stream().filter(some -> some.control() == control).findFirst().orElseThrow().range().orElseThrow();
            run.expect("range", range.minimum() == -1000L * unit && range.maximum() == 2000L * unit && range.defaultValue() == 125L * unit, range
                    + " for -" + unit + " to " + 2 * unit);
            for (var value : List.of(-1000L * unit, -1L, 0L, 333L, 1999L * unit, 2000L * unit)) {
                var before = new TreeMap<>(node.values);
                controls.set(control, value);
                before.put(property, value / 1000f);
                run.expect("driver", node.values.equals(before), control + " set to " + value + ": the node holds " + node.values + ", not " + before);
                for (var other : Fractions.PROPERTIES.entrySet()) {
                    var read = controls.get(other.getKey()).value().orElse(Long.MIN_VALUE);
                    run.expect("read-back", read == Math.round(node.values.get(other.getValue()) * 1000.0), other.getKey() + " reads " + read
                            + " where the node holds " + node.values.get(other.getValue()));
                }
            }
        });
    }

    private static String changes(Map<Integer, Integer> expected, Map<Integer, Integer> found) {
        var changes = new ArrayList<String>();
        expected.forEach((id, value) -> {
            if (!value.equals(found.get(id))) {
                changes.add(Integer.toHexString(id) + " = " + found.get(id) + ", not " + value);
            }
        });
        return String.join("; ", changes);
    }
}
