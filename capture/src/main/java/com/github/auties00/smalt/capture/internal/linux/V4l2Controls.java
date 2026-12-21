package com.github.auties00.smalt.capture.internal.linux;

import com.github.auties00.smalt.capture.CameraControl;
import com.github.auties00.smalt.capture.CameraControls;
import com.github.auties00.smalt.capture.CameraPosition;
import com.github.auties00.smalt.capture.exception.CaptureException;
import com.github.auties00.smalt.capture.internal.NativeCameraControls;

import java.lang.foreign.Arena;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;

import static java.lang.foreign.ValueLayout.JAVA_INT;

/**
 * Reads and adjusts the controls of a Video4Linux2 camera with {@code VIDIOC_QUERYCTRL},
 * {@code VIDIOC_QUERYMENU}, {@code VIDIOC_G_CTRL} and {@code VIDIOC_S_CTRL}.
 *
 * <p>Each {@link CameraControl} maps to a value control and, where the driver has one, the control that
 * switches its automatic mode: a boolean ({@code V4L2_CID_AUTOGAIN}, {@code V4L2_CID_AUTO_WHITE_BALANCE},
 * {@code V4L2_CID_FOCUS_AUTO}, {@code V4L2_CID_HUE_AUTO}), the {@code V4L2_CID_EXPOSURE_AUTO} menu, or the
 * automatic entry of the power-line frequency menu. Exposure is converted from the driver's units of 100
 * microseconds; pan and tilt are already in arc seconds. The iris is {@code V4L2_CID_IRIS_ABSOLUTE} and the
 * privacy shutter the boolean {@code V4L2_CID_PRIVACY}; V4L2 defines no roll control. Disabled controls are
 * left out, and so are read-only ones without an automatic mode.
 *
 * <p>The driver controls are reached through a {@link Driver}: the ioctls of a device node, or the parameters of a
 * PipeWire node of the {@code v4l2} plugin ({@link PipeWireCameraControls}), which publishes the same controls.
 */
final class V4l2Controls extends NativeCameraControls {
    /**
     * The microseconds of one unit of {@code V4L2_CID_EXPOSURE_ABSOLUTE}.
     */
    private static final long EXPOSURE_UNIT_MICROS = 100;

    /**
     * The frequencies of the power-line menu entries {@code DISABLED}, {@code 50HZ} and {@code 60HZ}.
     */
    private static final long[] FREQUENCIES = {0, 50, 60};

    private final Driver driver;

    private final Map<CameraControl, Binding> bindings;

    private V4l2Controls(Driver driver, List<Capability> capabilities, Map<CameraControl, Binding> bindings) {
        super(capabilities);
        this.driver = driver;
        this.bindings = bindings;
    }

    /**
     * Queries the controls of a camera.
     *
     * @param device the open camera
     * @return the controls; a camera whose driver answers no query offers none
     */
    static V4l2Controls query(V4l2Device device) {
        return query(new IoctlDriver(device));
    }

    /**
     * Queries the controls of a camera through a driver.
     *
     * @param driver the driver controls of the camera
     * @return the controls; a camera whose driver describes no control offers none
     */
    static V4l2Controls query(Driver driver) {
        var capabilities = new ArrayList<Capability>();
        var bindings = new EnumMap<CameraControl, Binding>(CameraControl.class);
        for (var control : CameraControl.values()) {
            var binding = bind(driver, control);
            if (binding != null) {
                bindings.put(control, binding);
                capabilities.add(binding.capability());
            }
        }
        return new V4l2Controls(driver, capabilities, bindings);
    }

    /**
     * Reads where a camera is mounted from {@code V4L2_CID_CAMERA_ORIENTATION}.
     *
     * @param device the open camera device
     * @return the position, {@link CameraPosition#UNKNOWN} when the driver lacks the control or
     * reports an unknown entry
     */
    static CameraPosition position(V4l2Device device) {
        try (var arena = Arena.ofConfined()) {
            var control = arena.allocate(V4l2.CONTROL);
            control.set(JAVA_INT, V4l2.CONTROL_ID, V4l2.CID_CAMERA_ORIENTATION);
            if (device.ioctl(V4l2.VIDIOC_G_CTRL, control) != 0) {
                return CameraPosition.UNKNOWN;
            }
            return switch (control.get(JAVA_INT, V4l2.CONTROL_VALUE)) {
                case V4l2.CAMERA_ORIENTATION_FRONT -> CameraPosition.FRONT;
                case V4l2.CAMERA_ORIENTATION_BACK -> CameraPosition.BACK;
                case V4l2.CAMERA_ORIENTATION_EXTERNAL -> CameraPosition.EXTERNAL;
                default -> CameraPosition.UNKNOWN;
            };
        }
    }

    /**
     * Finds the driver controls of one {@link CameraControl}.
     *
     * @return the binding, or {@code null} when the driver offers neither a value nor an automatic mode
     */
    private static Binding bind(Driver driver, CameraControl control) {
        return switch (control) {
            case BRIGHTNESS -> plain(driver, control, V4l2.CID_BRIGHTNESS, 0);
            case CONTRAST -> plain(driver, control, V4l2.CID_CONTRAST, 0);
            case HUE -> plain(driver, control, V4l2.CID_HUE, V4l2.CID_HUE_AUTO);
            case SATURATION -> plain(driver, control, V4l2.CID_SATURATION, 0);
            case SHARPNESS -> plain(driver, control, V4l2.CID_SHARPNESS, 0);
            case GAMMA -> plain(driver, control, V4l2.CID_GAMMA, 0);
            case GAIN -> plain(driver, control, V4l2.CID_GAIN, V4l2.CID_AUTOGAIN);
            case BACKLIGHT_COMPENSATION -> plain(driver, control, V4l2.CID_BACKLIGHT_COMPENSATION, 0);
            case WHITE_BALANCE -> plain(driver, control, V4l2.CID_WHITE_BALANCE_TEMPERATURE, V4l2.CID_AUTO_WHITE_BALANCE);
            case POWER_LINE_FREQUENCY -> powerLine(driver);
            case EXPOSURE -> exposure(driver);
            case FOCUS -> plain(driver, control, V4l2.CID_FOCUS_ABSOLUTE, V4l2.CID_FOCUS_AUTO);
            case ZOOM -> plain(driver, control, V4l2.CID_ZOOM_ABSOLUTE, 0);
            case PAN -> plain(driver, control, V4l2.CID_PAN_ABSOLUTE, 0);
            case TILT -> plain(driver, control, V4l2.CID_TILT_ABSOLUTE, 0);
            case IRIS -> plain(driver, control, V4l2.CID_IRIS_ABSOLUTE, 0);
            case PRIVACY -> plain(driver, control, V4l2.CID_PRIVACY, 0, V4l2.CTRL_TYPE_BOOLEAN);
            case ROLL -> null;
        };
    }

    /**
     * Binds an integer control and an optional boolean that switches its automatic mode.
     *
     * @param valueId the integer control
     * @param autoId the boolean control, or {@code 0} for none
     */
    private static Binding plain(Driver driver, CameraControl control, int valueId, int autoId) {
        return plain(driver, control, valueId, autoId, V4l2.CTRL_TYPE_INTEGER);
    }

    /**
     * Binds a value control of a type and an optional boolean that switches its automatic mode.
     *
     * @param valueId the value control
     * @param autoId the boolean control, or {@code 0} for none
     * @param valueType the {@code V4L2_CTRL_TYPE_*} the value control must have
     */
    private static Binding plain(Driver driver, CameraControl control, int valueId, int autoId, int valueType) {
        var value = driver.describe(valueId);
        var auto = autoId == 0 ? null : driver.describe(autoId);
        if (value != null && value.type() != valueType) {
            value = null;
        }
        if (auto != null && (auto.type() != V4l2.CTRL_TYPE_BOOLEAN || auto.readOnly())) {
            auto = null;
        }
        Optional<CameraControls.Range> range = Optional.empty();
        if (value != null && !value.readOnly()) {
            range = Optional.of(new CameraControls.Range(value.minimum(), value.maximum(), Math.max(1, value.step()),
                    clamp(value.defaultValue(), value.minimum(), value.maximum()), List.of()));
        }
        if (range.isEmpty() && auto == null) {
            return null;
        }
        return new Binding(new Capability(control, range, auto != null), value == null ? 0 : valueId,
                auto == null ? 0 : autoId, Kind.BOOLEAN_AUTO, 1);
    }

    /**
     * Binds the power-line frequency menu, whose automatic entry is the automatic mode.
     */
    private static Binding powerLine(Driver driver) {
        var menu = driver.describe(V4l2.CID_POWER_LINE_FREQUENCY);
        if (menu == null || menu.type() != V4l2.CTRL_TYPE_MENU || menu.readOnly()) {
            return null;
        }
        var values = new ArrayList<Long>();
        for (var index = 0; index < FREQUENCIES.length; index++) {
            if (driver.menuHas(menu, index)) {
                values.add(FREQUENCIES[index]);
            }
        }
        var automatic = driver.menuHas(menu, V4l2.PLF_AUTO);
        Optional<CameraControls.Range> range = Optional.empty();
        if (!values.isEmpty()) {
            var factory = menu.defaultValue() >= 0 && menu.defaultValue() < FREQUENCIES.length
                    ? FREQUENCIES[menu.defaultValue()] : values.getFirst();
            if (!values.contains(factory)) {
                factory = values.getFirst();
            }
            range = Optional.of(new CameraControls.Range(values.getFirst(), values.getLast(), 0, factory, values));
        }
        if (range.isEmpty() && !automatic) {
            return null;
        }
        return new Binding(new Capability(CameraControl.POWER_LINE_FREQUENCY, range, automatic),
                V4l2.CID_POWER_LINE_FREQUENCY, automatic ? V4l2.CID_POWER_LINE_FREQUENCY : 0, Kind.POWER_LINE, 1);
    }

    /**
     * Binds the absolute exposure time and the {@code V4L2_CID_EXPOSURE_AUTO} menu.
     */
    private static Binding exposure(Driver driver) {
        var value = driver.describe(V4l2.CID_EXPOSURE_ABSOLUTE);
        var mode = driver.describe(V4l2.CID_EXPOSURE_AUTO);
        if (value != null && (value.type() != V4l2.CTRL_TYPE_INTEGER || value.readOnly())) {
            value = null;
        }
        var automatic = false;
        if (mode != null && mode.type() == V4l2.CTRL_TYPE_MENU && !mode.readOnly()) {
            automatic = driver.menuHas(mode, V4l2.EXPOSURE_AUTO)
                    || driver.menuHas(mode, V4l2.EXPOSURE_APERTURE_PRIORITY);
        }
        Optional<CameraControls.Range> range = Optional.empty();
        if (value != null) {
            range = Optional.of(new CameraControls.Range(value.minimum() * EXPOSURE_UNIT_MICROS,
                    value.maximum() * EXPOSURE_UNIT_MICROS, Math.max(1, value.step()) * EXPOSURE_UNIT_MICROS,
                    clamp(value.defaultValue(), value.minimum(), value.maximum()) * EXPOSURE_UNIT_MICROS, List.of()));
        }
        if (range.isEmpty() && !automatic) {
            return null;
        }
        var autoEntry = automatic && driver.menuHas(mode, V4l2.EXPOSURE_AUTO)
                ? V4l2.EXPOSURE_AUTO : V4l2.EXPOSURE_APERTURE_PRIORITY;
        return new Binding(new Capability(CameraControl.EXPOSURE, range, automatic),
                value == null ? 0 : V4l2.CID_EXPOSURE_ABSOLUTE, automatic ? V4l2.CID_EXPOSURE_AUTO : 0, Kind.EXPOSURE,
                autoEntry);
    }

    private static int clamp(int value, int minimum, int maximum) {
        return Math.max(minimum, Math.min(maximum, value));
    }

    @Override
    protected State read(Capability capability) throws CaptureException {
        var binding = bindings.get(capability.control());
        var automatic = false;
        if (binding.autoId() != 0) {
            var mode = driver.get(binding.autoId());
            automatic = switch (binding.kind()) {
                case BOOLEAN_AUTO -> mode != 0;
                case POWER_LINE -> mode == V4l2.PLF_AUTO;
                case EXPOSURE -> mode == V4l2.EXPOSURE_AUTO || mode == V4l2.EXPOSURE_APERTURE_PRIORITY;
            };
        }
        if (binding.valueId() == 0) {
            return new State(OptionalLong.empty(), automatic);
        }
        var raw = driver.get(binding.valueId());
        return switch (binding.kind()) {
            case BOOLEAN_AUTO -> new State(OptionalLong.of(raw), automatic);
            case EXPOSURE -> new State(OptionalLong.of(raw * EXPOSURE_UNIT_MICROS), automatic);
            case POWER_LINE -> raw >= 0 && raw < FREQUENCIES.length
                    ? new State(OptionalLong.of(FREQUENCIES[raw]), false)
                    : new State(OptionalLong.empty(), automatic);
        };
    }

    @Override
    protected void write(Capability capability, long value) throws CaptureException {
        var binding = bindings.get(capability.control());
        switch (binding.kind()) {
            case BOOLEAN_AUTO -> {
                if (binding.autoId() != 0) {
                    driver.set(binding.autoId(), 0);
                }
                driver.set(binding.valueId(), (int) value);
            }
            case EXPOSURE -> {
                if (binding.autoId() != 0) {
                    driver.set(binding.autoId(), V4l2.EXPOSURE_MANUAL);
                }
                driver.set(binding.valueId(), (int) Math.round(value / (double) EXPOSURE_UNIT_MICROS));
            }
            case POWER_LINE -> {
                for (var index = 0; index < FREQUENCIES.length; index++) {
                    if (FREQUENCIES[index] == value) {
                        driver.set(binding.valueId(), index);
                        return;
                    }
                }
                throw new IllegalArgumentException("no power-line entry for " + value);
            }
        }
    }

    @Override
    protected void writeAutomatic(Capability capability, boolean automatic) throws CaptureException {
        var binding = bindings.get(capability.control());
        switch (binding.kind()) {
            case BOOLEAN_AUTO -> driver.set(binding.autoId(), automatic ? 1 : 0);
            case EXPOSURE -> driver.set(binding.autoId(), automatic ? binding.autoEntry() : V4l2.EXPOSURE_MANUAL);
            case POWER_LINE -> {
                if (automatic) {
                    driver.set(binding.autoId(), V4l2.PLF_AUTO);
                } else if (driver.get(binding.autoId()) == V4l2.PLF_AUTO) {
                    var fallback = capability.range().map(CameraControls.Range::defaultValue).orElse(0L);
                    write(capability, fallback);
                }
            }
        }
    }

    /**
     * How a binding switches its automatic mode and converts its value.
     */
    private enum Kind {
        /**
         * An integer value and a boolean automatic switch.
         */
        BOOLEAN_AUTO,

        /**
         * The power-line frequency menu, one control for both.
         */
        POWER_LINE,

        /**
         * The absolute exposure in 100 microsecond units and the exposure mode menu.
         */
        EXPOSURE
    }

    /**
     * The driver controls behind one {@link CameraControl}.
     *
     * @param capability what is offered
     * @param valueId the value control, or {@code 0}
     * @param autoId the control switching the automatic mode, or {@code 0}
     * @param kind how the controls are used
     * @param autoEntry the menu entry of the automatic mode of an exposure binding
     */
    private record Binding(Capability capability, int valueId, int autoId, Kind kind, int autoEntry) {
    }

    /**
     * What {@code VIDIOC_QUERYCTRL} answers for one control.
     *
     * @param id the {@code V4L2_CID_*} control
     * @param type the {@code V4L2_CTRL_TYPE_*}
     * @param minimum the smallest value, or the first menu entry
     * @param maximum the largest value, or the last menu entry, at least {@code minimum}
     * @param step the distance between two values
     * @param defaultValue the value of the driver's factory setting
     * @param readOnly whether the control is read-only
     */
    record Description(int id, int type, int minimum, int maximum, int step, int defaultValue, boolean readOnly) {
    }

    /**
     * The driver controls of a camera, in the units and with the menus of the driver.
     */
    interface Driver {
        /**
         * Describes a driver control.
         *
         * @param id the {@code V4L2_CID_*} control
         * @return its description, or {@code null} when the driver lacks it or disabled it
         */
        Description describe(int id);

        /**
         * Returns whether a menu control offers an entry.
         *
         * @param menu the menu control, as {@link #describe} described it
         * @param index the entry
         * @return whether the menu has the entry
         */
        boolean menuHas(Description menu, int index);

        /**
         * Reads a driver control.
         *
         * @param id the {@code V4L2_CID_*} control
         * @return the value, or the index of the menu entry
         * @throws CaptureException if the driver refuses
         */
        int get(int id) throws CaptureException;

        /**
         * Writes a driver control.
         *
         * @param id the {@code V4L2_CID_*} control
         * @param value the value, or the index of the menu entry
         * @throws CaptureException if the driver refuses
         */
        void set(int id, int value) throws CaptureException;
    }

    /**
     * The driver controls of an open device node, reached through {@code VIDIOC_QUERYCTRL},
     * {@code VIDIOC_QUERYMENU}, {@code VIDIOC_G_CTRL} and {@code VIDIOC_S_CTRL}.
     *
     * @param device the open camera
     */
    private record IoctlDriver(V4l2Device device) implements Driver {
        @Override
        public Description describe(int id) {
            try (var arena = Arena.ofConfined()) {
                var query = arena.allocate(V4l2.QUERYCTRL);
                query.set(JAVA_INT, V4l2.QUERYCTRL_ID, id);
                if (device.ioctl(V4l2.VIDIOC_QUERYCTRL, query) != 0 || query.get(JAVA_INT, V4l2.QUERYCTRL_ID) != id) {
                    return null;
                }
                var flags = query.get(JAVA_INT, V4l2.QUERYCTRL_FLAGS);
                if ((flags & V4l2.CTRL_FLAG_DISABLED) != 0) {
                    return null;
                }
                var minimum = query.get(JAVA_INT, V4l2.QUERYCTRL_MINIMUM);
                var maximum = query.get(JAVA_INT, V4l2.QUERYCTRL_MAXIMUM);
                if (maximum < minimum) {
                    return null;
                }
                return new Description(id, query.get(JAVA_INT, V4l2.QUERYCTRL_TYPE), minimum, maximum,
                        query.get(JAVA_INT, V4l2.QUERYCTRL_STEP), query.get(JAVA_INT, V4l2.QUERYCTRL_DEFAULT),
                        (flags & V4l2.CTRL_FLAG_READ_ONLY) != 0);
            }
        }

        @Override
        public boolean menuHas(Description menu, int index) {
            if (index < menu.minimum() || index > menu.maximum()) {
                return false;
            }
            try (var arena = Arena.ofConfined()) {
                var query = arena.allocate(V4l2.QUERYMENU);
                query.set(JAVA_INT, V4l2.QUERYMENU_ID, menu.id());
                query.set(JAVA_INT, V4l2.QUERYMENU_INDEX, index);
                return device.ioctl(V4l2.VIDIOC_QUERYMENU, query) == 0;
            }
        }

        @Override
        public int get(int id) throws CaptureException {
            try (var arena = Arena.ofConfined()) {
                var control = arena.allocate(V4l2.CONTROL);
                control.set(JAVA_INT, V4l2.CONTROL_ID, id);
                var error = device.ioctl(V4l2.VIDIOC_G_CTRL, control);
                if (error != 0) {
                    throw failure("VIDIOC_G_CTRL", id, error);
                }
                return control.get(JAVA_INT, V4l2.CONTROL_VALUE);
            }
        }

        @Override
        public void set(int id, int value) throws CaptureException {
            try (var arena = Arena.ofConfined()) {
                var control = arena.allocate(V4l2.CONTROL);
                control.set(JAVA_INT, V4l2.CONTROL_ID, id);
                control.set(JAVA_INT, V4l2.CONTROL_VALUE, value);
                var error = device.ioctl(V4l2.VIDIOC_S_CTRL, control);
                if (error != 0) {
                    throw failure("VIDIOC_S_CTRL", id, error);
                }
            }
        }

        /**
         * Builds the failure of a control request, for which {@code EACCES} means a control that cannot be
         * read or written.
         */
        private static CaptureException failure(String request, int id, int errno) {
            var message = request + " failed for control 0x" + Integer.toHexString(id);
            return errno == Posix.EACCES
                    ? new CaptureException.Unsupported("camera control", message + ": the driver does not allow it")
                    : Posix.failure(request, message, errno);
        }
    }
}
