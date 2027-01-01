package com.github.auties00.smalt.testkit.harness;

import com.github.auties00.smalt.image.Channel16Picture;
import com.github.auties00.smalt.image.Channel8Picture;
import com.github.auties00.smalt.image.ChannelFloatPicture;
import com.github.auties00.smalt.image.ChromaFormat;
import com.github.auties00.smalt.image.Picture;
import com.github.auties00.smalt.image.Rgba16Picture;
import com.github.auties00.smalt.image.RgbaPicture;
import com.github.auties00.smalt.image.Yuv16Picture;
import com.github.auties00.smalt.image.YuvPicture;

import java.lang.reflect.Array;
import java.lang.reflect.Modifier;
import java.nio.charset.StandardCharsets;
import java.util.Collection;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.OptionalLong;
import java.util.zip.CRC32C;

/**
 * A number for everything a value of Smalt's says: every sample of a picture or a sound, every byte of a packet, every
 * field of a description. What lies between the rows of a picture is not part of it.
 */
public final class ContentDigest {
    private final CRC32C sum = new CRC32C();
    private final CRC32C mixed = new CRC32C();
    private boolean said;

    private ContentDigest() {
    }

    /**
     * Returns the number of a value.
     *
     * @param value the value
     * @return its number, or 0 where nothing is known to read from it: a reader, a stream, a path
     */
    public static long of(Object value) {
        var digest = new ContentDigest();
        digest.add(value, 0);
        return digest.said ? digest.sum.getValue() << 32 ^ digest.mixed.getValue() | 1 : 0;
    }

    private void add(byte[] bytes, int from, int length) {
        said = true;
        sum.update(bytes, from, length);
        // a second sum that the order of whole blocks changes in another way
        mixed.update((int) sum.getValue() * 31 + length);
        mixed.update(bytes, from, length);
    }

    private void text(String text) {
        var bytes = text.getBytes(StandardCharsets.UTF_8);
        add(bytes, 0, bytes.length);
    }

    private void rows(Object samples, int stride, int across, int down) {
        for (var row = 0; row < down; row++) {
            array(samples, row * stride, across);
        }
    }

    private void array(Object samples, int from, int count) {
        switch (samples) {
            case byte[] some -> add(some, from, count);
            case short[] some -> {
                var bytes = new byte[count * 2];
                for (var at = 0; at < count; at++) {
                    bytes[2 * at] = (byte) some[from + at];
                    bytes[2 * at + 1] = (byte) (some[from + at] >> 8);
                }
                add(bytes, 0, bytes.length);
            }
            case float[] some -> {
                for (var at = 0; at < count; at++) {
                    number(Float.floatToIntBits(some[from + at]));
                }
            }
            case double[] some -> {
                for (var at = 0; at < count; at++) {
                    number(Double.doubleToLongBits(some[from + at]));
                }
            }
            case int[] some -> {
                for (var at = 0; at < count; at++) {
                    number(some[from + at]);
                }
            }
            default -> {
                for (var at = 0; at < count; at++) {
                    add(Array.get(samples, from + at), 1);
                }
            }
        }
    }

    private final byte[] buffer = new byte[8];

    private void number(long value) {
        for (var at = 0; at < 8; at++) {
            buffer[at] = (byte) (value >> 8 * at);
        }
        add(buffer, 0, 8);
    }

    private void add(Object value, int depth) {
        switch (value) {
            case null -> text("null");
            case Picture picture -> picture(picture);
            case Number number -> text(number.toString());
            case CharSequence text -> text(text.toString());
            case Boolean some -> text(some.toString());
            case Character some -> text(some.toString());
            case Enum<?> some -> text(some.name());
            case Optional<?> some -> add(some.orElse(null), depth + 1);
            case OptionalInt some -> text(some.toString());
            case OptionalLong some -> text(some.toString());
            case Map<?, ?> some -> some.entrySet().stream().map(entry -> of(entry.getKey()) * 31 + of(entry.getValue())).sorted().forEach(
                    this::number);
            case Collection<?> some when depth < 8 -> {
                number(some.size());
                if (some instanceof java.util.Set<?>) {
                    some.stream().map(ContentDigest::of).sorted().forEach(this::number);
                } else {
                    some.forEach(element -> add(element, depth + 1));
                }
            }
            default -> {
                var type = value.getClass();
                if (type.isArray()) {
                    number(Array.getLength(value));
                    array(value, 0, Array.getLength(value));
                } else if (type.getName().startsWith("com.github.auties00.smalt.") && depth < 8) {
                    members(value, type, depth);
                }
            }
        }
    }

    /** Adds the components of a record, and of another class the plain properties it has in public: getters without a side effect. */
    private void members(Object value, Class<?> type, int depth) {
        if (type.isRecord()) {
            for (var component : type.getRecordComponents()) {
                add(get(value, component.getAccessor()), depth + 1);
            }
            return;
        }
        // blocks of sound: what is behind the last sample is nobody's
        for (var frames : type.getMethods()) {
            if (type.getSimpleName().endsWith("AudioBuffer") && frames.getName().equals("frames") && frames.getParameterCount() == 0) {
                var count = (int) get(value, frames);
                number(count);
                try {
                    var planes = type.getMethod("planes").invoke(value);
                    for (var channel = 0; channel < Array.getLength(planes); channel++) {
                        array(Array.get(planes, channel), 0, count);
                    }
                } catch (ReflectiveOperationException missing) {
                    throw new IllegalStateException(missing);
                }
                return;
            }
        }
        // a class that says what it is: MediaInfo, MediaTags, PacketSideData
        try {
            if (Modifier.isPublic(type.getModifiers()) && type.getMethod("toString").getDeclaringClass() == type) {
                text(value.toString());
            }
        } catch (NoSuchMethodException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    private static Object get(Object value, java.lang.reflect.Method accessor) {
        try {
            accessor.setAccessible(true);
            return accessor.invoke(value);
        } catch (ReflectiveOperationException refused) {
            throw new IllegalStateException(accessor.toString(), refused);
        }
    }

    private void picture(Picture picture) {
        var width = picture.width();
        var height = picture.height();
        text(picture.getClass().getSimpleName() + " " + width + "x" + height + " " + picture.bitDepth() + " " + picture.hasAlpha());
        switch (picture) {
            case RgbaPicture some -> rows(some.pixels(), some.stride(), width * 4, height);
            case Rgba16Picture some -> rows(some.pixels(), some.stride(), width * 4, height);
            case Channel8Picture some -> rows(some.pixels(), some.stride(), width * some.channelCount(), height);
            case Channel16Picture some -> rows(some.pixels(), some.stride(), width * some.channelCount(), height);
            case ChannelFloatPicture some -> {
                for (var row = 0; row < height; row++) {
                    array(some.pixels(), row * some.stride(), width * some.channelCount());
                }
            }
            case YuvPicture some -> {
                text(some.chromaFormat() + " " + some.color());
                rows(some.y(), some.yStride(), width, height);
                if (some.chromaFormat() != ChromaFormat.MONOCHROME) {
                    rows(some.u(), some.uvStride(), some.chromaWidth(), some.chromaHeight());
                    rows(some.v(), some.uvStride(), some.chromaWidth(), some.chromaHeight());
                }
                if (some.alpha() != null) {
                    rows(some.alpha(), some.alphaStride(), width, height);
                }
            }
            case Yuv16Picture some -> {
                text(some.chromaFormat() + " " + some.color());
                rows(some.y(), some.yStride(), width, height);
                if (some.chromaFormat() != ChromaFormat.MONOCHROME) {
                    rows(some.u(), some.uvStride(), some.chromaWidth(), some.chromaHeight());
                    rows(some.v(), some.uvStride(), some.chromaWidth(), some.chromaHeight());
                }
                if (some.alpha() != null) {
                    rows(some.alpha(), some.alphaStride(), width, height);
                }
            }
        }
    }
}
