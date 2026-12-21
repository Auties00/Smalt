package com.github.auties00.smalt.capture.internal.linux;

import com.github.auties00.smalt.capture.CameraControl;
import com.github.auties00.smalt.capture.CameraControls;
import com.github.auties00.smalt.capture.exception.CaptureException;
import com.github.auties00.smalt.capture.internal.NativeCameraControls;

import java.util.ArrayList;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.TreeSet;

/**
 * Reads and adjusts the controls of a PipeWire camera through the parameters of its node: the {@code PropInfo}
 * objects that describe the controls, the {@code Props} object that holds their values, and a {@code Props} object
 * set on the node to change one.
 *
 * <p>A node of PipeWire's {@code v4l2} plugin publishes the controls of its Video4Linux2 driver: the picture controls
 * under the video properties ({@code SPA_PROP_brightness} and the like) and every other one under
 * {@code SPA_PROP_START_CUSTOM} plus its {@code V4L2_CID_*} id, integers as a step range, booleans as booleans and
 * menus as an integer with a label per entry. They are mapped as {@link V4l2Controls} maps the controls of a device
 * node, with the same units and automatic modes. {@code SPA_PROP_exposure} is {@code V4L2_CID_EXPOSURE}, which is
 * not offered, before PipeWire 1.4.8 and {@code V4L2_CID_EXPOSURE_ABSOLUTE} from 1.4.8 on: the custom property of the
 * other one tells them apart, and the daemon's version where the node has neither.
 *
 * <p>Other nodes, such as those of the {@code libcamera} plugin, offer their picture controls (brightness, contrast,
 * hue, saturation, sharpness and gamma) in the node's units, a fractional value in thousandths of the node's unit,
 * without automatic modes. A node that does not report the values of its controls, as the {@code libcamera} plugin,
 * reads them as unknown. The exposure and gain of a {@code libcamera} camera follow its automatic exposure, which the
 * plugin switches on and whose state it does not report, so they are not offered.
 *
 * <p>A connection without write permission on the node, which the camera portal may grant, lists the controls but
 * cannot change them: a change throws {@link CaptureException.Unsupported}.
 */
final class PipeWireCameraControls {
    /**
     * The picture controls of the video properties and the Video4Linux2 controls a {@code v4l2} node publishes them
     * for, in every PipeWire release; {@code SPA_PROP_exposure} is resolved apart.
     */
    private static final Map<Integer, Integer> V4L2_PICTURE = Map.of(
            SpaPod.PROP_BRIGHTNESS, V4l2.CID_BRIGHTNESS,
            SpaPod.PROP_CONTRAST, V4l2.CID_CONTRAST,
            SpaPod.PROP_SATURATION, V4l2.CID_SATURATION,
            SpaPod.PROP_HUE, V4l2.CID_HUE,
            SpaPod.PROP_GAMMA, V4l2.CID_GAMMA,
            SpaPod.PROP_GAIN, V4l2.CID_GAIN,
            SpaPod.PROP_SHARPNESS, V4l2.CID_SHARPNESS);

    /**
     * The picture controls of a node of another plugin, by the video property that holds them.
     */
    private static final Map<CameraControl, Integer> PICTURE = Map.of(
            CameraControl.BRIGHTNESS, SpaPod.PROP_BRIGHTNESS,
            CameraControl.CONTRAST, SpaPod.PROP_CONTRAST,
            CameraControl.HUE, SpaPod.PROP_HUE,
            CameraControl.SATURATION, SpaPod.PROP_SATURATION,
            CameraControl.SHARPNESS, SpaPod.PROP_SHARPNESS,
            CameraControl.GAMMA, SpaPod.PROP_GAMMA);

    /**
     * The first PipeWire release whose {@code v4l2} plugin publishes {@code V4L2_CID_EXPOSURE_ABSOLUTE} as
     * {@code SPA_PROP_exposure}.
     */
    private static final int[] ABSOLUTE_EXPOSURE_SINCE = {1, 4, 8};

    /**
     * The units of a node's fractional value in a control's value.
     */
    private static final int FRACTION_SCALE = 1000;

    private PipeWireCameraControls() {
        throw new AssertionError();
    }

    /**
     * The parameters of a camera node.
     */
    interface Node {
        /**
         * Returns the node's parameters of an id.
         *
         * @param id the parameter id, {@link SpaPod#PARAM_PROP_INFO} or {@link SpaPod#PARAM_PROPS}
         * @return the parameters' pods, in native byte order
         * @throws CaptureException if the node cannot list them
         */
        List<byte[]> params(int id) throws CaptureException;

        /**
         * Sets the node's {@code Props} parameter.
         *
         * @param props the {@code Props} object, in native byte order
         * @throws CaptureException if the node refuses it
         */
        void setProps(byte[] props) throws CaptureException;

        /**
         * Returns whether the connection may change the node's parameters.
         *
         * @return whether it has write permission on the node
         */
        boolean writable();
    }

    /**
     * Returns the parameters of a camera node of a connection.
     *
     * @param graph the connection
     * @param node the camera node
     * @return the parameters
     */
    static Node of(PipeWireGraph graph, PipeWireGraph.Node node) {
        return new Node() {
            @Override
            public List<byte[]> params(int id) throws CaptureException {
                return graph.params(node.id(), id);
            }

            @Override
            public void setProps(byte[] props) throws CaptureException {
                graph.setParam(node.id(), SpaPod.PARAM_PROPS, props);
            }

            @Override
            public boolean writable() {
                return node.writable();
            }
        };
    }

    /**
     * Lists the controls of a camera node.
     *
     * @param node the node's parameters
     * @param properties the node's properties, which tell the plugin
     * @param version the daemon's version, or {@code null} when unknown
     * @return the controls
     * @throws CaptureException if the node cannot list its {@code PropInfo} parameters or one is malformed
     */
    static NativeCameraControls query(Node node, Map<String, String> properties, String version) throws CaptureException {
        var infos = new LinkedHashMap<Integer, SpaPod.PropInfo>();
        for (var pod : node.params(SpaPod.PARAM_PROP_INFO)) {
            var info = SpaPod.readPropInfo(pod);
            if (info != null) {
                infos.putIfAbsent(info.id(), info);
            }
        }
        if (PipeWireCameraFormats.v4l2Path(properties) != null) {
            return V4l2Controls.query(new V4l2Driver(node, v4l2Controls(infos, version)));
        }
        return Picture.of(node, infos);
    }

    /**
     * Returns the Video4Linux2 controls a node of the {@code v4l2} plugin publishes.
     *
     * @param infos the node's {@code PropInfo} parameters by property
     * @param version the daemon's version, or {@code null} when unknown
     * @return the descriptions by {@code V4L2_CID_*} control
     */
    static Map<Integer, SpaPod.PropInfo> v4l2Controls(Map<Integer, SpaPod.PropInfo> infos, String version) {
        var controls = new HashMap<Integer, SpaPod.PropInfo>();
        for (var info : infos.values()) {
            if (Integer.compareUnsigned(info.id(), SpaPod.PROP_START_CUSTOM) >= 0) {
                controls.put(info.id() - SpaPod.PROP_START_CUSTOM, info);
            }
        }
        for (var info : infos.values()) {
            var id = V4L2_PICTURE.get(info.id());
            if (id != null) {
                controls.putIfAbsent(id, info);
            }
        }
        var exposure = infos.get(SpaPod.PROP_EXPOSURE);
        if (exposure != null) {
            boolean absolute;
            if (controls.containsKey(V4l2.CID_EXPOSURE_ABSOLUTE)) {
                absolute = false;
            } else if (controls.containsKey(V4l2.CID_EXPOSURE)) {
                absolute = true;
            } else {
                absolute = atLeast(version, ABSOLUTE_EXPOSURE_SINCE);
            }
            controls.putIfAbsent(absolute ? V4l2.CID_EXPOSURE_ABSOLUTE : V4l2.CID_EXPOSURE, exposure);
        }
        return controls;
    }

    /**
     * Returns whether a version is at least another.
     *
     * @param version the version, such as {@code 1.0.5}, or {@code null}
     * @param minimum the major, minor and micro numbers it must reach
     * @return whether it reaches them; {@code false} for an unknown or unreadable version
     */
    static boolean atLeast(String version, int[] minimum) {
        if (version == null) {
            return false;
        }
        var parts = version.split("\\.");
        for (var index = 0; index < minimum.length; index++) {
            var number = index < parts.length ? leadingNumber(parts[index]) : 0;
            if (number < 0) {
                return false;
            }
            if (number != minimum[index]) {
                return number > minimum[index];
            }
        }
        return true;
    }

    /**
     * Returns the number a version part starts with.
     *
     * @return the number, or {@code -1} when the part starts with no digit or the number has more than 6 digits
     */
    private static int leadingNumber(String part) {
        var length = 0;
        while (length < part.length() && length <= 6 && Character.isDigit(part.charAt(length))) {
            length++;
        }
        return length == 0 || length > 6 ? -1 : Integer.parseInt(part.substring(0, length));
    }

    /**
     * Throws when the connection may not change the node.
     *
     * @throws CaptureException.Unsupported if it has no write permission on the node
     */
    private static void requireWritable(Node node) throws CaptureException.Unsupported {
        if (!node.writable()) {
            throw new CaptureException.Unsupported("camera control", "PipeWire does not let this application change "
                    + "the camera's controls: the camera portal granted no write permission on its node");
        }
    }

    /**
     * Reads the value a node reports for a property.
     *
     * @return the value, the bits of a {@code Float}, or {@code null} when the node reports none
     * @throws CaptureException if the node cannot list its {@code Props} parameter or it is malformed
     */
    private static SpaPod.Values reported(Node node, int property) throws CaptureException {
        for (var pod : node.params(SpaPod.PARAM_PROPS)) {
            var props = SpaPod.readProps(pod);
            var values = props == null ? null : props.get(property);
            if (values != null && values.fixed() != null) {
                return values;
            }
        }
        return null;
    }

    /**
     * The Video4Linux2 controls of a node of the {@code v4l2} plugin.
     *
     * @param node the node's parameters
     * @param controls the descriptions by {@code V4L2_CID_*} control
     */
    record V4l2Driver(Node node, Map<Integer, SpaPod.PropInfo> controls) implements V4l2Controls.Driver {
        @Override
        public V4l2Controls.Description describe(int id) {
            var info = controls.get(id);
            if (info == null) {
                return null;
            }
            var type = info.type();
            var values = type.values();
            if (values.isEmpty()) {
                return null;
            }
            var initial = values.getFirst()[0];
            if (type.type() == SpaPod.TYPE_BOOL) {
                return new V4l2Controls.Description(id, V4l2.CTRL_TYPE_BOOLEAN, 0, 1, 1, initial != 0 ? 1 : 0, false);
            }
            if (type.type() != SpaPod.TYPE_INT) {
                return null;
            }
            if (!info.labels().isEmpty()) {
                var entries = new TreeSet<>(info.labels());
                return new V4l2Controls.Description(id, V4l2.CTRL_TYPE_MENU, entries.first(), entries.last(), 1, initial, false);
            }
            return switch (type.choice()) {
                case SpaPod.CHOICE_STEP -> values.size() < 4 || values.get(2)[0] < values.get(1)[0] ? null
                        : new V4l2Controls.Description(id, V4l2.CTRL_TYPE_INTEGER, values.get(1)[0], values.get(2)[0],
                        values.get(3)[0], initial, false);
                case SpaPod.CHOICE_RANGE -> values.size() < 3 || values.get(2)[0] < values.get(1)[0] ? null
                        : new V4l2Controls.Description(id, V4l2.CTRL_TYPE_INTEGER, values.get(1)[0], values.get(2)[0], 1,
                        initial, false);
                default -> null;
            };
        }

        @Override
        public boolean menuHas(V4l2Controls.Description menu, int index) {
            var info = controls.get(menu.id());
            return info != null && info.labels().contains(index);
        }

        @Override
        public int get(int id) throws CaptureException {
            var info = controls.get(id);
            var values = reported(node, info.id());
            if (values == null || (values.type() != SpaPod.TYPE_INT && values.type() != SpaPod.TYPE_BOOL)) {
                throw new CaptureException.DeviceFailure("pw_node_enum_params",
                        "the PipeWire camera reports no value of its control " + info.name());
            }
            return values.fixed()[0];
        }

        @Override
        public void set(int id, int value) throws CaptureException {
            requireWritable(node);
            var info = controls.get(id);
            var bool = info.type().type() == SpaPod.TYPE_BOOL;
            node.setProps(SpaPod.props(info.id(), bool ? SpaPod.TYPE_BOOL : SpaPod.TYPE_INT,
                    bool ? (value != 0 ? 1 : 0) : value));
        }
    }

    /**
     * The picture controls of a node of another plugin.
     */
    static final class Picture extends NativeCameraControls {
        private final Node node;

        private final Map<CameraControl, SpaPod.PropInfo> infos;

        private Picture(Node node, List<Capability> capabilities, Map<CameraControl, SpaPod.PropInfo> infos) {
            super(capabilities);
            this.node = node;
            this.infos = infos;
        }

        /**
         * Maps the picture controls a node describes.
         *
         * @param node the node's parameters
         * @param described the node's {@code PropInfo} parameters by property
         * @return the controls
         */
        static Picture of(Node node, Map<Integer, SpaPod.PropInfo> described) {
            var capabilities = new ArrayList<Capability>();
            var infos = new EnumMap<CameraControl, SpaPod.PropInfo>(CameraControl.class);
            for (var control : CameraControl.values()) {
                var property = PICTURE.get(control);
                var info = property == null ? null : described.get(property);
                var range = info == null ? null : range(info.type());
                if (range != null) {
                    capabilities.add(new Capability(control, Optional.of(range), false));
                    infos.put(control, info);
                }
            }
            return new Picture(node, capabilities, infos);
        }

        /**
         * Converts the type of a control to the values it takes: an integer range, a fractional range in thousandths,
         * or the alternatives of an enumeration.
         *
         * @return the range, or {@code null} for a type without one
         */
        private static CameraControls.Range range(SpaPod.Values type) {
            var values = type.values();
            if (type.type() != SpaPod.TYPE_INT && type.type() != SpaPod.TYPE_FLOAT) {
                return null;
            }
            var numbers = new long[values.size()];
            for (var index = 0; index < numbers.length; index++) {
                numbers[index] = value(type.type(), values.get(index)[0]);
            }
            switch (type.choice()) {
                case SpaPod.CHOICE_RANGE, SpaPod.CHOICE_STEP -> {
                    if (numbers.length < 3 || numbers[2] < numbers[1]) {
                        return null;
                    }
                    var step = type.choice() == SpaPod.CHOICE_STEP && type.type() == SpaPod.TYPE_INT && numbers.length > 3
                            ? Math.max(1, numbers[3]) : 1;
                    return new CameraControls.Range(numbers[1], numbers[2], step,
                            Math.clamp(numbers[0], numbers[1], numbers[2]), List.of());
                }
                case SpaPod.CHOICE_ENUM -> {
                    var accepted = new TreeSet<Long>();
                    for (var index = numbers.length > 1 ? 1 : 0; index < numbers.length; index++) {
                        accepted.add(numbers[index]);
                    }
                    if (accepted.isEmpty()) {
                        return null;
                    }
                    var initial = accepted.contains(numbers[0]) ? numbers[0] : accepted.first();
                    return new CameraControls.Range(accepted.first(), accepted.last(), 0, initial, List.copyOf(accepted));
                }
                default -> {
                    return null;
                }
            }
        }

        /**
         * Converts a value of a node to a control's value.
         *
         * @param type {@link SpaPod#TYPE_INT}, or {@link SpaPod#TYPE_FLOAT} for the bits of a fractional value
         */
        private static long value(int type, int raw) {
            return type == SpaPod.TYPE_FLOAT ? Math.round((double) Float.intBitsToFloat(raw) * FRACTION_SCALE) : raw;
        }

        @Override
        protected State read(Capability capability) throws CaptureException {
            var info = infos.get(capability.control());
            var values = reported(node, info.id());
            if (values == null || values.type() != info.type().type()) {
                return new State(OptionalLong.empty(), false);
            }
            return new State(OptionalLong.of(value(values.type(), values.fixed()[0])), false);
        }

        @Override
        protected void write(Capability capability, long value) throws CaptureException {
            requireWritable(node);
            var info = infos.get(capability.control());
            var fractional = info.type().type() == SpaPod.TYPE_FLOAT;
            node.setProps(SpaPod.props(info.id(), fractional ? SpaPod.TYPE_FLOAT : SpaPod.TYPE_INT,
                    fractional ? Float.floatToRawIntBits((float) ((double) value / FRACTION_SCALE)) : (int) value));
        }

        @Override
        protected void writeAutomatic(Capability capability, boolean automatic) {
            throw new AssertionError("no picture control has an automatic mode");
        }
    }
}
