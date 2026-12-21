package com.github.auties00.smalt.capture.internal.linux;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

/**
 * Builds the {@code PropInfo} and {@code Props} pods of a camera node by hand, from the layouts of spa/pod/pod.h and
 * spa/param/props.h and as PipeWire's {@code v4l2} and {@code libcamera} plugins fill them, independently of
 * {@link SpaPod}'s writer.
 */
final class PropPods {
    /** The {@code SPA_TYPE_*} ids of spa/utils/type.h. */
    static final int BOOL = 2, ID = 3, INT = 4, FLOAT = 6, STRING = 8, STRUCT = 14, OBJECT = 15, CHOICE = 19;

    /** The {@code SPA_CHOICE_*} ids of spa/pod/pod.h. */
    static final int RANGE = 1, STEP = 2, ENUM = 3;

    /** The {@code SPA_TYPE_OBJECT_PropInfo} and {@code _Props} object types, the {@code SPA_PARAM_*} ids. */
    static final int OBJECT_PROP_INFO = 0x40001, OBJECT_PROPS = 0x40002, PARAM_PROP_INFO = 1, PARAM_PROPS = 2;

    /** The {@code SPA_PROP_INFO_*} keys. */
    static final int INFO_ID = 1, INFO_TYPE = 3, INFO_LABELS = 4, INFO_DESCRIPTION = 7;

    /** {@code SPA_PROP_device}, {@code _deviceName} and {@code _deviceFd}, which a {@code v4l2} node lists first. */
    static final int DEVICE = 0x101, DEVICE_NAME = 0x102, DEVICE_FD = 0x103;

    /** The video properties, from {@code SPA_PROP_START_Video} (0x20000) on, and {@code SPA_PROP_START_CUSTOM}. */
    static final int BRIGHTNESS = 0x20001, CONTRAST = 0x20002, SATURATION = 0x20003, HUE = 0x20004, GAMMA = 0x20005,
            EXPOSURE = 0x20006, GAIN = 0x20007, SHARPNESS = 0x20008, CUSTOM = 0x100_0000;

    private final ByteBuffer buffer = ByteBuffer.allocate(4096).order(ByteOrder.nativeOrder());
    private final List<Integer> starts = new ArrayList<>();

    private PropPods begin(int type) {
        starts.add(buffer.position());
        buffer.putInt(0).putInt(type);
        return this;
    }

    private PropPods end() {
        var start = starts.removeLast();
        buffer.putInt(start, buffer.position() - start - 8);
        while (buffer.position() % 8 != 0) {
            buffer.put((byte) 0);
        }
        return this;
    }

    private PropPods ints(int... values) {
        for (var value : values) {
            buffer.putInt(value);
        }
        return this;
    }

    private PropPods string(String value) {
        var bytes = value.getBytes(StandardCharsets.UTF_8);
        begin(STRING);
        buffer.put(bytes).put((byte) 0);
        return end();
    }

    private PropPods object(int objectType, int param) {
        return begin(OBJECT).ints(objectType, param);
    }

    private byte[] bytes() {
        return Arrays.copyOf(buffer.array(), buffer.position());
    }

    /** Starts a {@code PropInfo} object with its id. */
    private static PropPods info(int id) {
        return new PropPods().object(OBJECT_PROP_INFO, PARAM_PROP_INFO).ints(INFO_ID, 0, 4, ID, id, 0);
    }

    /** Ends a {@code PropInfo} object with its description. */
    private byte[] described(String description) {
        ints(INFO_DESCRIPTION, 0).string(description);
        return end().bytes();
    }

    /** {@code SPA_POD_CHOICE_STEP_Int(default, min, max, step)}, as the {@code v4l2} plugin describes an integer. */
    static byte[] integer(int id, String description, int initial, int minimum, int maximum, int step) {
        var pod = info(id).ints(INFO_TYPE, 0).begin(CHOICE).ints(STEP, 0, 4, INT, initial, minimum, maximum, step).end();
        return pod.described(description);
    }

    /** {@code SPA_POD_CHOICE_Bool(default)}: an enumeration of the default, the default and its negation. */
    static byte[] bool(int id, String description, boolean initial) {
        var value = initial ? 1 : 0;
        var pod = info(id).ints(INFO_TYPE, 0).begin(CHOICE).ints(ENUM, 0, 4, BOOL, value, value, 1 - value).end();
        return pod.described(description);
    }

    /** A plain {@code Int} default and a struct of labels, as the {@code v4l2} plugin describes a menu. */
    static byte[] menu(int id, String description, int initial, Map<Integer, String> labels) {
        var pod = info(id).ints(INFO_TYPE, 0, 4, INT, initial, 0);
        pod.ints(INFO_DESCRIPTION, 0).string(description);
        pod.ints(INFO_LABELS, 0).begin(STRUCT);
        labels.entrySet().stream().sorted(Map.Entry.comparingByKey()).forEach(entry -> {
            pod.ints(4, INT, entry.getKey(), 0);
            pod.string(entry.getValue());
        });
        pod.end();
        return pod.end().bytes();
    }

    /** {@code SPA_POD_CHOICE_RANGE_Int(default, min, max)}, as the {@code libcamera} plugin describes an integer. */
    static byte[] intRange(int id, String description, int initial, int minimum, int maximum) {
        var pod = info(id).ints(INFO_TYPE, 0).begin(CHOICE).ints(RANGE, 0, 4, INT, initial, minimum, maximum).end();
        return pod.described(description);
    }

    /** {@code SPA_POD_CHOICE_RANGE_Float(default, min, max)}, as the {@code libcamera} plugin describes a fraction. */
    static byte[] floatRange(int id, String description, float initial, float minimum, float maximum) {
        var pod = info(id).ints(INFO_TYPE, 0).begin(CHOICE).ints(RANGE, 0, 4, FLOAT, Float.floatToRawIntBits(initial),
                Float.floatToRawIntBits(minimum), Float.floatToRawIntBits(maximum)).end();
        return pod.described(description);
    }

    /** A property described by a plain string, as the {@code v4l2} plugin describes its device path. */
    static byte[] stringInfo(int id, String description, String value) {
        var pod = info(id).ints(INFO_DESCRIPTION, 0).string(description);
        pod.ints(INFO_TYPE, 0).string(value);
        return pod.end().bytes();
    }

    /** A property described by a plain {@code Int}, as the {@code v4l2} plugin describes its descriptor. */
    static byte[] intInfo(int id, String description, int value) {
        var pod = info(id).ints(INFO_DESCRIPTION, 0).string(description);
        pod.ints(INFO_TYPE, 0, 4, INT, value, 0);
        return pod.end().bytes();
    }

    /**
     * A {@code Props} object with the device's strings first, as the {@code v4l2} plugin reports it, then the values:
     * an {@link Integer} as an {@code Int}, a {@link Boolean} as a {@code Bool}, a {@link Float} as a {@code Float}.
     *
     * @param values the property ids and their values, alternating
     */
    static byte[] props(Object... values) {
        var pod = new PropPods().object(OBJECT_PROPS, PARAM_PROPS);
        pod.ints(DEVICE, 0).string("/dev/video0");
        for (var index = 0; index < values.length; index += 2) {
            var key = (int) values[index];
            switch (values[index + 1]) {
                case Integer value -> pod.ints(key, 0, 4, INT, value, 0);
                case Boolean value -> pod.ints(key, 0, 4, BOOL, value ? 1 : 0, 0);
                case Float value -> pod.ints(key, 0, 4, FLOAT, Float.floatToRawIntBits(value), 0);
                default -> throw new IllegalArgumentException(String.valueOf(values[index + 1]));
            }
        }
        return pod.end().bytes();
    }
}
