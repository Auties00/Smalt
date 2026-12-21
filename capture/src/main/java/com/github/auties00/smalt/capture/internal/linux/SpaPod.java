package com.github.auties00.smalt.capture.internal.linux;

import com.github.auties00.smalt.capture.exception.CaptureException;

import java.lang.foreign.MemorySegment;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static java.lang.foreign.ValueLayout.JAVA_BYTE;

/**
 * Builds and reads the Simple Plugin API (SPA) plain old data ({@code spa_pod}) values that PipeWire
 * negotiates stream formats with.
 *
 * <p>A pod is a header of two native-endian 32-bit words, the body size and the type, followed by
 * the body and padding to 8 bytes. An object pod's body is its object type and parameter id
 * followed by properties, each a key, flags and a pod; a choice pod's body is its choice type,
 * flags and a child header followed by the child bodies back to back. This class writes the video
 * {@code EnumFormat} objects a capture stream offers and the {@code Buffers} and {@code Meta}
 * parameters it answers a format with, and reads the {@code Format} the producer chose and, property by
 * property with their choices, the {@code EnumFormat} objects a camera node offers. For a camera's controls it
 * reads the {@code PropInfo} objects that describe them and the {@code Props} object that holds their values,
 * and writes a {@code Props} object that changes one.
 */
final class SpaPod {
    /**
     * The pod types used.
     */
    static final int TYPE_BOOL = 2, TYPE_ID = 3, TYPE_INT = 4, TYPE_LONG = 5, TYPE_FLOAT = 6, TYPE_STRING = 8,
            TYPE_RECTANGLE = 10, TYPE_FRACTION = 11, TYPE_STRUCT = 14, TYPE_OBJECT = 15, TYPE_CHOICE = 19;

    /**
     * The choice types used: {@code SPA_CHOICE_None}, {@code _Range}, {@code _Step}, {@code _Enum} and
     * {@code _Flags}.
     */
    static final int CHOICE_NONE = 0, CHOICE_RANGE = 1, CHOICE_STEP = 2, CHOICE_ENUM = 3, CHOICE_FLAGS = 4;

    /**
     * The {@code SPA_TYPE_OBJECT_PropInfo} and {@code SPA_TYPE_OBJECT_Props} object types.
     */
    static final int OBJECT_PROP_INFO = 0x40001, OBJECT_PROPS = 0x40002;

    /**
     * The {@code SPA_TYPE_OBJECT_Format} object type.
     */
    static final int OBJECT_FORMAT = 0x40003;

    /**
     * The {@code SPA_TYPE_OBJECT_ParamBuffers} object type.
     */
    static final int OBJECT_PARAM_BUFFERS = 0x40004;

    /**
     * The {@code SPA_TYPE_OBJECT_ParamMeta} object type.
     */
    static final int OBJECT_PARAM_META = 0x40005;

    /**
     * The {@code SPA_PARAM_PropInfo} and {@code SPA_PARAM_Props} parameter ids.
     */
    static final int PARAM_PROP_INFO = 1, PARAM_PROPS = 2;

    /**
     * The keys of a {@code PropInfo} object: {@code SPA_PROP_INFO_id}, {@code _name}, {@code _type},
     * {@code _labels} and {@code _description}.
     */
    static final int KEY_INFO_ID = 1, KEY_INFO_NAME = 2, KEY_INFO_TYPE = 3, KEY_INFO_LABELS = 4, KEY_INFO_DESCRIPTION = 7;

    /**
     * The video properties: {@code SPA_PROP_brightness}, {@code _contrast}, {@code _saturation}, {@code _hue},
     * {@code _gamma}, {@code _exposure}, {@code _gain} and {@code _sharpness}.
     */
    static final int PROP_BRIGHTNESS = 0x20001, PROP_CONTRAST = 0x20002, PROP_SATURATION = 0x20003, PROP_HUE = 0x20004,
            PROP_GAMMA = 0x20005, PROP_EXPOSURE = 0x20006, PROP_GAIN = 0x20007, PROP_SHARPNESS = 0x20008;

    /**
     * {@code SPA_PROP_START_CUSTOM}, from which a plugin numbers the controls of its own: PipeWire's {@code v4l2} and
     * {@code libcamera} plugins add the driver's or the camera's own control id to it.
     */
    static final int PROP_START_CUSTOM = 0x100_0000;

    /**
     * The longest string read from a pod, in bytes.
     */
    private static final int MAX_STRING = 4096;

    /**
     * The {@code SPA_PARAM_EnumFormat} and {@code SPA_PARAM_Format} parameter ids.
     */
    static final int PARAM_ENUM_FORMAT = 3, PARAM_FORMAT = 4;

    /**
     * The {@code SPA_PARAM_Buffers} and {@code SPA_PARAM_Meta} parameter ids.
     */
    static final int PARAM_BUFFERS = 5, PARAM_META = 6;

    /**
     * The {@code SPA_PARAM_BUFFERS_dataType} key.
     */
    static final int KEY_BUFFERS_DATA_TYPE = 6;

    /**
     * The {@code SPA_PARAM_META_type} and {@code SPA_PARAM_META_size} keys.
     */
    static final int KEY_META_TYPE = 1, KEY_META_SIZE = 2;

    /**
     * The {@code SPA_META_Cursor} metadata type.
     */
    static final int META_CURSOR = 5;

    /**
     * The property flags of a modifier list: {@code SPA_POD_PROP_FLAG_MANDATORY}, so that only a
     * DMA-BUF format of the producer matches the object, and {@code SPA_POD_PROP_FLAG_DONT_FIXATE},
     * so that the choice among the modifiers stays with the producer, which allocates the buffers.
     */
    static final int PROP_MANDATORY = 1 << 3, PROP_DONT_FIXATE = 1 << 4;

    /**
     * The {@code DRM_FORMAT_MOD_LINEAR} modifier: rows of pixels in plain memory order.
     */
    static final long MODIFIER_LINEAR = 0;

    /**
     * The {@code DRM_FORMAT_MOD_INVALID} modifier, which also stands for a modifier this class could
     * not read.
     */
    static final long MODIFIER_INVALID = 0x00FF_FFFF_FFFF_FFFFL;

    /**
     * The format keys: {@code SPA_FORMAT_mediaType}, {@code _mediaSubtype}, {@code _VIDEO_format},
     * {@code _VIDEO_modifier}, {@code _VIDEO_size} and {@code _VIDEO_framerate}.
     */
    static final int KEY_MEDIA_TYPE = 1, KEY_MEDIA_SUBTYPE = 2, KEY_VIDEO_FORMAT = 0x20001, KEY_VIDEO_MODIFIER = 0x20002,
            KEY_VIDEO_SIZE = 0x20003, KEY_VIDEO_FRAMERATE = 0x20004;

    /**
     * The {@code SPA_MEDIA_TYPE_video} media type and {@code SPA_MEDIA_SUBTYPE_raw} subtype.
     */
    static final int MEDIA_VIDEO = 2, SUBTYPE_RAW = 1;

    /**
     * The compressed video subtypes a camera may send: {@code SPA_MEDIA_SUBTYPE_h264},
     * {@code _mjpg} and {@code _h265}.
     */
    static final int SUBTYPE_H264 = 0x20001, SUBTYPE_MJPG = 0x20002, SUBTYPE_H265 = 0x2000E;

    /**
     * The most values a choice may hold.
     */
    private static final int MAX_CHOICE_VALUES = 4096;

    /**
     * The largest frame side the offered format allows.
     */
    static final int MAX_SIDE = 16_384;

    /**
     * The highest frame rate the offered format allows; the session paces the frames itself, so any
     * producer rate is accepted.
     */
    static final int MAX_RATE = 1_000;

    private SpaPod() {
        throw new AssertionError();
    }

    /**
     * Builds the failure raised for data that is not a valid pod.
     *
     * @param message the description of the violation
     * @return the failure
     */
    private static CaptureException.DeviceFailure malformed(String message) {
        return new CaptureException.DeviceFailure("read SPA pod", message);
    }

    /**
     * Builds the {@code EnumFormat} of a raw video capture stream.
     *
     * @param formats the {@code spa_video_format} ids accepted, preferred first
     * @param width the preferred width, or {@code 0} for none
     * @param height the preferred height, or {@code 0} for none
     * @param rate the preferred frames per second; every rate up to {@value #MAX_RATE} is offered
     * @return the pod, in native byte order
     */
    static byte[] videoEnumFormat(List<Integer> formats, int width, int height, int rate) {
        return videoEnumFormat(formats, width, height, rate, new long[0]);
    }

    /**
     * Builds the {@code EnumFormat} of a raw video capture stream, in DMA-BUF memory when modifiers
     * are given.
     *
     * @param formats the {@code spa_video_format} ids accepted, preferred first
     * @param width the preferred width, or {@code 0} for none
     * @param height the preferred height, or {@code 0} for none
     * @param rate the preferred frames per second; every rate up to {@value #MAX_RATE} is offered
     * @param modifiers the DRM format modifiers accepted, preferred first; empty for buffers without
     * a modifier, which are shared memory
     * @return the pod, in native byte order
     */
    static byte[] videoEnumFormat(List<Integer> formats, int width, int height, int rate, long[] modifiers) {
        var buffer = ByteBuffer.allocate(512).order(ByteOrder.nativeOrder());
        var object = begin(buffer, TYPE_OBJECT);
        buffer.putInt(OBJECT_FORMAT).putInt(PARAM_ENUM_FORMAT);
        property(buffer, KEY_MEDIA_TYPE);
        id(buffer, MEDIA_VIDEO);
        property(buffer, KEY_MEDIA_SUBTYPE);
        id(buffer, SUBTYPE_RAW);
        property(buffer, KEY_VIDEO_FORMAT);
        var choice = begin(buffer, TYPE_CHOICE);
        buffer.putInt(CHOICE_ENUM).putInt(0).putInt(4).putInt(TYPE_ID);
        buffer.putInt(formats.getFirst());
        for (var format : formats) {
            buffer.putInt(format);
        }
        end(buffer, choice);
        if (modifiers.length > 0) {
            buffer.putInt(KEY_VIDEO_MODIFIER).putInt(PROP_MANDATORY | PROP_DONT_FIXATE);
            choice = begin(buffer, TYPE_CHOICE);
            buffer.putInt(CHOICE_ENUM).putInt(0).putInt(8).putInt(TYPE_LONG);
            buffer.putLong(modifiers[0]);
            for (var modifier : modifiers) {
                buffer.putLong(modifier);
            }
            end(buffer, choice);
        }
        property(buffer, KEY_VIDEO_SIZE);
        choice = begin(buffer, TYPE_CHOICE);
        buffer.putInt(CHOICE_RANGE).putInt(0).putInt(8).putInt(TYPE_RECTANGLE);
        buffer.putInt(width > 0 ? width : 1920).putInt(height > 0 ? height : 1080);
        buffer.putInt(1).putInt(1);
        buffer.putInt(MAX_SIDE).putInt(MAX_SIDE);
        end(buffer, choice);
        property(buffer, KEY_VIDEO_FRAMERATE);
        choice = begin(buffer, TYPE_CHOICE);
        buffer.putInt(CHOICE_RANGE).putInt(0).putInt(8).putInt(TYPE_FRACTION);
        buffer.putInt(rate).putInt(1);
        buffer.putInt(0).putInt(1);
        buffer.putInt(MAX_RATE).putInt(1);
        end(buffer, choice);
        end(buffer, object);
        return finish(buffer);
    }

    /**
     * Builds the {@code EnumFormat} a camera stream offers for one media subtype.
     *
     * <p>A raw subtype lists the {@code spa_video_format} ids accepted; the compressed subtypes have
     * none. A mode fixes the size and the frame rate; without one the size and the rate are ranges whose
     * defaults, 1280x720 at 30 frames per second, are what the producer fixates to when it can.
     *
     * @param subtype {@link #SUBTYPE_RAW}, {@link #SUBTYPE_MJPG}, {@link #SUBTYPE_H264} or {@link #SUBTYPE_H265}
     * @param formats the {@code spa_video_format} ids accepted for a raw subtype, preferred first
     * @param width the width, or {@code 0} for any
     * @param height the height, or {@code 0} for any
     * @param rateNumerator the frame rate numerator, or {@code 0} for any rate
     * @param rateDenominator the frame rate denominator
     * @return the pod, in native byte order
     */
    static byte[] cameraEnumFormat(int subtype, List<Integer> formats, int width, int height, int rateNumerator,
                                   int rateDenominator) {
        var buffer = ByteBuffer.allocate(256 + 4 * formats.size()).order(ByteOrder.nativeOrder());
        var object = begin(buffer, TYPE_OBJECT);
        buffer.putInt(OBJECT_FORMAT).putInt(PARAM_ENUM_FORMAT);
        property(buffer, KEY_MEDIA_TYPE);
        id(buffer, MEDIA_VIDEO);
        property(buffer, KEY_MEDIA_SUBTYPE);
        id(buffer, subtype);
        if (subtype == SUBTYPE_RAW) {
            property(buffer, KEY_VIDEO_FORMAT);
            var choice = begin(buffer, TYPE_CHOICE);
            buffer.putInt(CHOICE_ENUM).putInt(0).putInt(4).putInt(TYPE_ID);
            buffer.putInt(formats.getFirst());
            for (var format : formats) {
                buffer.putInt(format);
            }
            end(buffer, choice);
        }
        property(buffer, KEY_VIDEO_SIZE);
        if (width > 0 && height > 0) {
            buffer.putInt(8).putInt(TYPE_RECTANGLE).putInt(width).putInt(height);
        } else {
            var choice = begin(buffer, TYPE_CHOICE);
            buffer.putInt(CHOICE_RANGE).putInt(0).putInt(8).putInt(TYPE_RECTANGLE);
            buffer.putInt(1280).putInt(720).putInt(1).putInt(1).putInt(MAX_SIDE).putInt(MAX_SIDE);
            end(buffer, choice);
        }
        property(buffer, KEY_VIDEO_FRAMERATE);
        if (rateNumerator > 0 && rateDenominator > 0) {
            buffer.putInt(8).putInt(TYPE_FRACTION).putInt(rateNumerator).putInt(rateDenominator);
        } else {
            var choice = begin(buffer, TYPE_CHOICE);
            buffer.putInt(CHOICE_RANGE).putInt(0).putInt(8).putInt(TYPE_FRACTION);
            buffer.putInt(30).putInt(1).putInt(0).putInt(1).putInt(MAX_RATE).putInt(1);
            end(buffer, choice);
        }
        end(buffer, object);
        return finish(buffer);
    }

    /**
     * Reads a video format object, an {@code EnumFormat} a node offers or the {@code Format} a stream
     * negotiated, property by property.
     *
     * <p>Each property's value is kept with its choice: a plain value reads as a choice of type
     * {@link #CHOICE_NONE} holding it. A {@code None} choice holds one value; a {@code Range} its default,
     * minimum and maximum; a {@code Step} those and the step; an {@code Enum} its default then the
     * alternatives. Values of the types {@code Bool}, {@code Id} and {@code Int} are one number, {@code Float}
     * one number as well (its bits), {@code Rectangle} (width, height) and {@code Fraction} (numerator,
     * denominator) two, {@code Long} two as well (low and high 32 bits); values of other types are left out.
     *
     * @param bytes the pod, in native byte order
     * @return the properties by key, or {@code null} when the pod is not a {@code Format} object
     * @throws CaptureException.DeviceFailure if a size or offset leaves the pod, or a choice holds more than
     * 4096 values
     */
    static Map<Integer, Values> readObject(byte[] bytes) throws CaptureException.DeviceFailure {
        return readObject(bytes, OBJECT_FORMAT);
    }

    /**
     * Reads the values of a {@code Props} object, as {@link #readObject(byte[])} reads those of a format.
     *
     * @param bytes the pod, in native byte order
     * @return the properties by key, or {@code null} when the pod is not a {@code Props} object
     * @throws CaptureException.DeviceFailure if a size or offset leaves the pod, or a choice holds more than
     * 4096 values
     */
    static Map<Integer, Values> readProps(byte[] bytes) throws CaptureException.DeviceFailure {
        return readObject(bytes, OBJECT_PROPS);
    }

    /**
     * Reads the properties of an object of a type, keeping their choices.
     *
     * @return the properties by key, or {@code null} when the pod is not an object of the type
     * @throws CaptureException.DeviceFailure if a size or offset leaves the pod, or a choice holds more than
     * 4096 values
     */
    private static Map<Integer, Values> readObject(byte[] bytes, int objectType) throws CaptureException.DeviceFailure {
        var buffer = ByteBuffer.wrap(bytes).order(ByteOrder.nativeOrder());
        var end = openObject(buffer, objectType);
        if (end < 0) {
            return null;
        }
        var properties = new LinkedHashMap<Integer, Values>();
        while (buffer.position() + 16 <= end) {
            var key = buffer.getInt();
            var flags = buffer.getInt();
            var valueSize = buffer.getInt();
            var valueType = buffer.getInt();
            var bodyStart = buffer.position();
            if (valueSize < 0 || bodyStart + (long) valueSize > end) {
                throw malformed("an SPA property of " + Integer.toUnsignedLong(valueSize) + " bytes leaves its object");
            }
            var values = values(buffer, flags, valueType, valueSize, bodyStart);
            if (values != null) {
                properties.put(key, values);
            }
            buffer.position((int) Math.min(end, bodyStart + ((valueSize + 7L) & ~7L)));
        }
        return properties;
    }

    /**
     * Reads the header of an object pod and positions the buffer at its first property.
     *
     * @param buffer the pod, positioned at its start
     * @param objectType the object type expected
     * @return the position of the object's end, or {@code -1} when the pod is not an object of the type
     * @throws CaptureException.DeviceFailure if the pod leaves the buffer
     */
    private static int openObject(ByteBuffer buffer, int objectType) throws CaptureException.DeviceFailure {
        if (buffer.remaining() < 8) {
            throw malformed("an SPA pod of " + buffer.remaining() + " bytes");
        }
        var size = buffer.getInt();
        var type = buffer.getInt();
        if (size < 0 || 8L + size > buffer.limit()) {
            throw malformed("an SPA pod of " + Integer.toUnsignedLong(size) + " bytes leaves its buffer");
        }
        if (type != TYPE_OBJECT) {
            return -1;
        }
        if (size < 8) {
            throw malformed("an SPA object of " + size + " bytes");
        }
        if (buffer.getInt() != objectType) {
            return -1;
        }
        buffer.getInt();
        return 8 + size;
    }

    /**
     * Reads a {@code PropInfo} object, the description of one control of a node.
     *
     * <p>The type is read as {@link #readObject(byte[])} reads a property: a plain value, the default and the bounds
     * of a {@code Range} choice, those and the step of a {@code Step} choice, or the default then the alternatives of
     * an {@code Enum} choice. The labels of an enumerated control are pairs of a value and its name, of which the
     * values of type {@code Int} are kept.
     *
     * @param bytes the pod, in native byte order
     * @return the description, or {@code null} when the pod is not a {@code PropInfo} object, or one without an id
     * or without a type this class reads
     * @throws CaptureException.DeviceFailure if a size or offset leaves the pod, or a choice or the labels hold more
     * than 4096 values
     */
    static PropInfo readPropInfo(byte[] bytes) throws CaptureException.DeviceFailure {
        var buffer = ByteBuffer.wrap(bytes).order(ByteOrder.nativeOrder());
        var end = openObject(buffer, OBJECT_PROP_INFO);
        if (end < 0) {
            return null;
        }
        Integer id = null;
        Values type = null;
        String name = null;
        String description = null;
        var labels = new ArrayList<Integer>();
        while (buffer.position() + 16 <= end) {
            var key = buffer.getInt();
            var flags = buffer.getInt();
            var valueSize = buffer.getInt();
            var valueType = buffer.getInt();
            var bodyStart = buffer.position();
            if (valueSize < 0 || bodyStart + (long) valueSize > end) {
                throw malformed("an SPA property of " + Integer.toUnsignedLong(valueSize) + " bytes leaves its object");
            }
            switch (key) {
                case KEY_INFO_ID -> id = valueType == TYPE_ID && valueSize >= 4 ? buffer.getInt(bodyStart) : null;
                case KEY_INFO_TYPE -> type = values(buffer, flags, valueType, valueSize, bodyStart);
                case KEY_INFO_NAME -> name = valueType == TYPE_STRING ? string(buffer, bodyStart, valueSize) : null;
                case KEY_INFO_DESCRIPTION -> description = valueType == TYPE_STRING ? string(buffer, bodyStart, valueSize) : null;
                case KEY_INFO_LABELS -> {
                    if (valueType == TYPE_STRUCT) {
                        labels(buffer, bodyStart, valueSize, labels);
                    }
                }
                default -> {
                }
            }
            buffer.position((int) Math.min(end, bodyStart + ((valueSize + 7L) & ~7L)));
        }
        if (id == null || type == null) {
            return null;
        }
        return new PropInfo(id, description != null ? description : name == null ? "" : name, type, List.copyOf(labels));
    }

    /**
     * Reads a string pod's body: the bytes up to the first {@code NUL}, at most 4096 of them.
     */
    private static String string(ByteBuffer buffer, int start, int size) {
        var length = 0;
        while (length < Math.min(size, MAX_STRING) && buffer.get(start + length) != 0) {
            length++;
        }
        var bytes = new byte[length];
        buffer.get(start, bytes);
        return new String(bytes, StandardCharsets.UTF_8);
    }

    /**
     * Reads the values of the {@code Int} labels of a struct of value and name pairs.
     *
     * @throws CaptureException.DeviceFailure if a member leaves the struct or the struct holds more than 4096 labels
     */
    private static void labels(ByteBuffer buffer, int start, int size, List<Integer> labels)
            throws CaptureException.DeviceFailure {
        var end = start + size;
        var position = start;
        for (var index = 0; position + 8 <= end; index++) {
            var memberSize = buffer.getInt(position);
            var memberType = buffer.getInt(position + 4);
            if (memberSize < 0 || position + 8L + memberSize > end) {
                throw malformed("an SPA struct member of " + Integer.toUnsignedLong(memberSize) + " bytes leaves its struct");
            }
            if (index % 2 == 0 && memberType == TYPE_INT && memberSize >= 4) {
                if (labels.size() >= MAX_CHOICE_VALUES) {
                    throw malformed("an SPA struct of more than " + MAX_CHOICE_VALUES + " labels");
                }
                labels.add(buffer.getInt(position + 8));
            }
            position = (int) Math.min(end, position + 8 + ((memberSize + 7L) & ~7L));
        }
    }

    /**
     * The description of a control, read from a {@code PropInfo} object.
     *
     * @param id the property that holds the control's value in a {@code Props} object
     * @param name the control's name, the description of the object, else its name, else empty
     * @param type the type of the value, with its default, range or alternatives
     * @param labels the values of an enumerated control that have a name, in the object's order; empty for others
     */
    record PropInfo(int id, String name, Values type, List<Integer> labels) {
    }

    /**
     * Builds a {@code Props} object that sets one property.
     *
     * @param key the property, such as {@link #PROP_BRIGHTNESS}
     * @param type the pod type of the value: {@link #TYPE_BOOL}, {@link #TYPE_INT} or {@link #TYPE_FLOAT}
     * @param value the value; the bits of a {@code Float}
     * @return the pod, in native byte order
     */
    static byte[] props(int key, int type, int value) {
        var buffer = ByteBuffer.allocate(48).order(ByteOrder.nativeOrder());
        var object = begin(buffer, TYPE_OBJECT);
        buffer.putInt(OBJECT_PROPS).putInt(PARAM_PROPS);
        buffer.putInt(key).putInt(0).putInt(4).putInt(type).putInt(value).putInt(0);
        end(buffer, object);
        return finish(buffer);
    }

    /**
     * Reads the value of a property, a plain pod or a choice, at the buffer's position.
     *
     * @param flags the property's flags
     * @param valueType the pod type of the value
     * @param valueSize the size of the value's body
     * @param bodyStart the position of the value's body, which lies within the buffer
     * @return the values, or {@code null} for a type this class does not read
     * @throws CaptureException.DeviceFailure if a choice is malformed or holds more than 4096 values
     */
    private static Values values(ByteBuffer buffer, int flags, int valueType, int valueSize, int bodyStart)
            throws CaptureException.DeviceFailure {
        var choice = CHOICE_NONE;
        var childType = valueType;
        var childSize = valueSize;
        var start = bodyStart;
        var count = 1;
        if (valueType == TYPE_CHOICE) {
            if (valueSize < 16) {
                throw malformed("an SPA choice of " + valueSize + " bytes");
            }
            choice = buffer.getInt(bodyStart);
            childSize = buffer.getInt(bodyStart + 8);
            childType = buffer.getInt(bodyStart + 12);
            start = bodyStart + 16;
            if (childSize <= 0 || childSize > valueSize) {
                throw malformed("an SPA choice of values of " + childSize + " bytes");
            }
            count = (valueSize - 16) / childSize;
            if (count > MAX_CHOICE_VALUES) {
                throw malformed("an SPA choice of " + count + " values");
            }
        }
        var width = switch (childType) {
            case TYPE_BOOL, TYPE_ID, TYPE_INT, TYPE_FLOAT -> 1;
            case TYPE_LONG, TYPE_RECTANGLE, TYPE_FRACTION -> 2;
            default -> 0;
        };
        if (width == 0 || childSize < 4 * width) {
            return null;
        }
        var values = new ArrayList<int[]>(count);
        for (var index = 0; index < count; index++) {
            var at = start + index * childSize;
            if (at + 4L * width > bodyStart + valueSize) {
                break;
            }
            values.add(width == 1 ? new int[]{buffer.getInt(at)} : new int[]{buffer.getInt(at), buffer.getInt(at + 4)});
        }
        return new Values(choice, childType, flags, List.copyOf(values));
    }

    /**
     * The value of a property of a format object, with its choice.
     *
     * @param choice the choice type, {@link #CHOICE_NONE} for a plain value
     * @param type the pod type of the values
     * @param flags the property's flags
     * @param values the values, each one or two numbers
     */
    record Values(int choice, int type, int flags, List<int[]> values) {
        /**
         * Returns the value a producer fixates to: the only value of a plain property, the default of a
         * choice.
         *
         * @return the value, or {@code null} when the choice holds none
         */
        int[] fixed() {
            return values.isEmpty() ? null : values.getFirst();
        }

        /**
         * Returns the distinct alternatives of the property: the value of a plain property, the values of
         * an enumeration, and the default and the maximum of a range or step, whose other values cannot be
         * listed.
         *
         * @return the alternatives, default first
         */
        List<int[]> alternatives() {
            var picked = switch (choice) {
                case CHOICE_NONE -> values.isEmpty() ? List.<int[]>of() : List.of(values.getFirst());
                case CHOICE_RANGE, CHOICE_STEP -> values.size() < 3 ? List.<int[]>of() : List.of(values.get(0), values.get(2));
                case CHOICE_ENUM -> values;
                default -> List.<int[]>of();
            };
            var distinct = new ArrayList<int[]>();
            for (var value : picked) {
                if (distinct.stream().noneMatch(seen -> Arrays.equals(seen, value))) {
                    distinct.add(value);
                }
            }
            return distinct;
        }
    }

    /**
     * Builds the {@code Buffers} parameter that restricts a stream's buffers to memory types.
     *
     * @param dataTypes the mask of {@code spa_data_type} values accepted, each as {@code 1 << type}
     * @return the pod, in native byte order
     */
    static byte[] buffers(int dataTypes) {
        var buffer = ByteBuffer.allocate(64).order(ByteOrder.nativeOrder());
        var object = begin(buffer, TYPE_OBJECT);
        buffer.putInt(OBJECT_PARAM_BUFFERS).putInt(PARAM_BUFFERS);
        property(buffer, KEY_BUFFERS_DATA_TYPE);
        var choice = begin(buffer, TYPE_CHOICE);
        buffer.putInt(CHOICE_FLAGS).putInt(0).putInt(4).putInt(TYPE_INT).putInt(dataTypes);
        end(buffer, choice);
        end(buffer, object);
        return finish(buffer);
    }

    /**
     * Builds the {@code Meta} parameter that asks for the pointer's metadata on every buffer.
     *
     * @param size the preferred size of the metadata, a {@code spa_meta_cursor} with its bitmap
     * @param minSize the smallest size accepted
     * @param maxSize the largest size accepted
     * @return the pod, in native byte order
     */
    static byte[] cursorMeta(int size, int minSize, int maxSize) {
        var buffer = ByteBuffer.allocate(96).order(ByteOrder.nativeOrder());
        var object = begin(buffer, TYPE_OBJECT);
        buffer.putInt(OBJECT_PARAM_META).putInt(PARAM_META);
        property(buffer, KEY_META_TYPE);
        id(buffer, META_CURSOR);
        property(buffer, KEY_META_SIZE);
        var choice = begin(buffer, TYPE_CHOICE);
        buffer.putInt(CHOICE_RANGE).putInt(0).putInt(4).putInt(TYPE_INT).putInt(size).putInt(minSize).putInt(maxSize);
        end(buffer, choice);
        end(buffer, object);
        return finish(buffer);
    }

    /**
     * Returns the bytes written to a buffer.
     */
    private static byte[] finish(ByteBuffer buffer) {
        var bytes = new byte[buffer.position()];
        buffer.flip().get(bytes);
        return bytes;
    }

    /**
     * Writes a pod header with a placeholder size.
     *
     * @return the position of the header
     */
    private static int begin(ByteBuffer buffer, int type) {
        var at = buffer.position();
        buffer.putInt(0).putInt(type);
        return at;
    }

    /**
     * Sets the size of a pod begun at a position and pads it to 8 bytes.
     */
    private static void end(ByteBuffer buffer, int at) {
        buffer.putInt(at, buffer.position() - at - 8);
        while ((buffer.position() & 7) != 0) {
            buffer.put((byte) 0);
        }
    }

    /**
     * Writes a property's key and flags.
     */
    private static void property(ByteBuffer buffer, int key) {
        buffer.putInt(key).putInt(0);
    }

    /**
     * Writes an id pod.
     */
    private static void id(ByteBuffer buffer, int value) {
        buffer.putInt(4).putInt(TYPE_ID).putInt(value).putInt(0);
    }

    /**
     * Reads a raw video {@code Format}.
     *
     * @param pod the parameter the stream received
     * @return the format, or {@code null} when the pod is not a raw video format with a format id
     * and a size
     * @throws CaptureException.DeviceFailure if a size or offset leaves the pod
     */
    static VideoFormat readVideoFormat(MemorySegment pod) throws CaptureException.DeviceFailure {
        if (pod.byteSize() < 8) {
            throw malformed("an SPA pod of " + pod.byteSize() + " bytes");
        }
        var head = ByteBuffer.allocate(8).order(ByteOrder.nativeOrder());
        head.put(pod.asSlice(0, 8).toArray(JAVA_BYTE)).flip();
        var size = Integer.toUnsignedLong(head.getInt());
        if (size > 64 * 1024 || 8 + size > pod.byteSize()) {
            throw malformed("an SPA pod of " + size + " bytes leaves its buffer");
        }
        var bytes = pod.asSlice(0, 8 + size).toArray(JAVA_BYTE);
        return readVideoFormat(bytes);
    }

    /**
     * Reads a raw video {@code Format} from its bytes.
     *
     * @param bytes the pod, in native byte order
     * @return the format, or {@code null} when the pod is not a raw video format with a format id
     * and a size
     * @throws CaptureException.DeviceFailure if a size or offset leaves the pod
     */
    static VideoFormat readVideoFormat(byte[] bytes) throws CaptureException.DeviceFailure {
        var buffer = ByteBuffer.wrap(bytes).order(ByteOrder.nativeOrder());
        if (bytes.length < 8) {
            throw malformed("an SPA pod of " + bytes.length + " bytes");
        }
        var size = buffer.getInt();
        var type = buffer.getInt();
        if (size < 0 || 8L + size > bytes.length) {
            throw malformed("an SPA pod of " + Integer.toUnsignedLong(size) + " bytes leaves its buffer");
        }
        if (type != TYPE_OBJECT) {
            return null;
        }
        if (size < 8) {
            throw malformed("an SPA object of " + size + " bytes");
        }
        if (buffer.getInt() != OBJECT_FORMAT) {
            return null;
        }
        buffer.getInt();
        var end = 8 + size;
        var mediaType = -1;
        var subtype = -1;
        var format = -1;
        var width = 0;
        var height = 0;
        var rateNumerator = 0;
        var rateDenominator = 0;
        var dmaBuf = false;
        var modifier = MODIFIER_INVALID;
        while (buffer.position() + 16 <= end) {
            var key = buffer.getInt();
            buffer.getInt();
            var valueSize = buffer.getInt();
            var valueType = buffer.getInt();
            var bodyStart = buffer.position();
            if (valueSize < 0 || bodyStart + (long) valueSize > end) {
                throw malformed("an SPA property of " + Integer.toUnsignedLong(valueSize) + " bytes leaves its object");
            }
            var valueStart = bodyStart;
            var valueKind = valueType;
            var valueBytes = valueSize;
            if (valueType == TYPE_CHOICE) {
                if (valueSize < 16) {
                    throw malformed("an SPA choice of " + valueSize + " bytes");
                }
                var choiceType = buffer.getInt(bodyStart);
                valueBytes = buffer.getInt(bodyStart + 8);
                valueKind = buffer.getInt(bodyStart + 12);
                valueStart = bodyStart + 16;
                if (valueBytes < 0 || valueStart + (long) valueBytes > bodyStart + valueSize) {
                    throw malformed("an SPA choice child leaves its choice");
                }
                if (choiceType != CHOICE_NONE && key != KEY_VIDEO_MODIFIER) {
                    valueKind = -1;
                }
            }
            var needed = switch (valueKind) {
                case TYPE_ID, TYPE_INT -> 4;
                case TYPE_LONG, TYPE_RECTANGLE, TYPE_FRACTION -> 8;
                default -> 0;
            };
            if (valueBytes < needed) {
                throw malformed("an SPA value of type " + valueKind + " has " + valueBytes + " bytes");
            }
            switch (key) {
                case KEY_MEDIA_TYPE -> mediaType = valueKind == TYPE_ID ? buffer.getInt(valueStart) : -1;
                case KEY_MEDIA_SUBTYPE -> subtype = valueKind == TYPE_ID ? buffer.getInt(valueStart) : -1;
                case KEY_VIDEO_FORMAT -> format = valueKind == TYPE_ID ? buffer.getInt(valueStart) : -1;
                case KEY_VIDEO_MODIFIER -> {
                    dmaBuf = true;
                    modifier = valueKind == TYPE_LONG ? buffer.getLong(valueStart) : MODIFIER_INVALID;
                }
                case KEY_VIDEO_SIZE -> {
                    if (valueKind == TYPE_RECTANGLE) {
                        width = buffer.getInt(valueStart);
                        height = buffer.getInt(valueStart + 4);
                    }
                }
                case KEY_VIDEO_FRAMERATE -> {
                    if (valueKind == TYPE_FRACTION) {
                        rateNumerator = buffer.getInt(valueStart);
                        rateDenominator = buffer.getInt(valueStart + 4);
                    }
                }
                default -> {
                }
            }
            buffer.position((int) Math.min(end, bodyStart + ((valueSize + 7L) & ~7L)));
        }
        if (mediaType != MEDIA_VIDEO || subtype != SUBTYPE_RAW || format < 0 || width <= 0 || height <= 0) {
            return null;
        }
        return new VideoFormat(format, width, height, rateNumerator, rateDenominator, dmaBuf, modifier);
    }

    /**
     * Describes a negotiated raw video format.
     *
     * @param format the {@code spa_video_format} id
     * @param width the width in pixels
     * @param height the height in pixels
     * @param rateNumerator the frame rate numerator, or {@code 0} when variable
     * @param rateDenominator the frame rate denominator
     * @param dmaBuf whether the format has a modifier, so its buffers are DMA-BUFs
     * @param modifier the DRM format modifier, the default of a choice the producer has not fixated
     * yet; {@link #MODIFIER_INVALID} without one, or when it is not a {@code long}
     */
    record VideoFormat(int format, int width, int height, int rateNumerator, int rateDenominator, boolean dmaBuf, long modifier) {
        /**
         * Returns whether the buffers can be read as rows of pixels through a plain mapping.
         *
         * @return {@code true} for shared memory and for linear DMA-BUFs
         */
        boolean mappable() {
            return !dmaBuf || modifier == MODIFIER_LINEAR;
        }
    }
}
