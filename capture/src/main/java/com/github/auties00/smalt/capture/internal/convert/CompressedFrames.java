package com.github.auties00.smalt.capture.internal.convert;

import com.github.auties00.smalt.capture.CameraPixelFormat;

import java.io.ByteArrayOutputStream;
import java.util.List;
import java.util.Objects;

/**
 * Inspects and rewrites the compressed frames cameras send: finds the key frames of H.264 and HEVC access
 * units and turns length-prefixed (ISO/IEC 14496-15) NAL units into the Annex B byte stream.
 *
 * <p>Every method bounds its reads by the array, so a truncated or corrupt frame is handled without
 * failing: it is simply not a key frame, or its malformed tail is dropped.
 */
public final class CompressedFrames {
    /**
     * The H.264 NAL unit type of a coded slice of an IDR picture (ITU-T H.264 table 7-1).
     */
    private static final int H264_IDR = 5;

    /**
     * The first HEVC NAL unit type of an IRAP picture, {@code BLA_W_LP} (ITU-T H.265 table 7-1).
     */
    private static final int HEVC_FIRST_IRAP = 16;

    /**
     * The last HEVC NAL unit type of an IRAP picture, {@code RSV_IRAP_VCL23}.
     */
    private static final int HEVC_LAST_IRAP = 23;

    /**
     * The Annex B start code written before each NAL unit.
     */
    private static final byte[] START_CODE = {0, 0, 0, 1};

    /**
     * Prevents instantiation.
     */
    private CompressedFrames() {
        throw new AssertionError();
    }

    /**
     * Returns whether a frame can be decoded without the frames before it.
     *
     * <p>Every Motion-JPEG frame is; an H.264 access unit is when it holds a coded slice of an IDR picture,
     * and an HEVC access unit when it holds a slice of an IRAP picture (BLA, IDR or CRA).
     *
     * @param format the compressed format
     * @param data the frame, in the Annex B byte stream format for H.264 and HEVC
     * @param length the number of bytes of the frame
     * @return whether the frame is a key frame
     * @throws IllegalArgumentException if {@code format} is not compressed
     */
    public static boolean keyFrame(CameraPixelFormat format, byte[] data, int length) {
        Objects.requireNonNull(data, "data");
        return switch (format) {
            case MJPEG -> true;
            case H264 -> containsNal(data, length, false);
            case HEVC -> containsNal(data, length, true);
            default -> throw new IllegalArgumentException(format + " is not a compressed format");
        };
    }

    /**
     * Scans the start codes of an Annex B stream for a NAL unit of a random-access picture.
     *
     * @param hevc whether the stream is HEVC rather than H.264
     * @return whether such a NAL unit was found
     */
    private static boolean containsNal(byte[] data, int length, boolean hevc) {
        var end = Math.min(length, data.length);
        var zeros = 0;
        for (var index = 0; index < end; index++) {
            var value = data[index];
            if (value == 0) {
                zeros++;
                continue;
            }
            if (value == 1 && zeros >= 2 && index + 1 < end) {
                var header = data[index + 1] & 0xFF;
                if (hevc) {
                    var type = (header >> 1) & 0x3F;
                    if (type >= HEVC_FIRST_IRAP && type <= HEVC_LAST_IRAP) {
                        return true;
                    }
                } else if ((header & 0x1F) == H264_IDR) {
                    return true;
                }
            }
            zeros = 0;
        }
        return false;
    }

    /**
     * Converts length-prefixed NAL units to the Annex B byte stream, optionally preceded by parameter sets.
     *
     * <p>Each NAL unit of {@code data} is preceded by its length in {@code lengthSize} big-endian bytes, as
     * the {@code avc1} and {@code hvc1} sample formats store it; a length that runs past the end of the data
     * ends the conversion.
     *
     * @param data the length-prefixed NAL units
     * @param length the number of bytes of {@code data}
     * @param lengthSize the bytes of each length prefix, 1, 2 or 4
     * @param parameterSets the NAL units written first, each with its own start code (the parameter sets of a
     * key frame), or an empty list
     * @return the byte stream
     * @throws IllegalArgumentException if {@code lengthSize} is not 1, 2 or 4
     */
    public static byte[] toAnnexB(byte[] data, int length, int lengthSize, List<byte[]> parameterSets) {
        if (lengthSize != 1 && lengthSize != 2 && lengthSize != 4) {
            throw new IllegalArgumentException("invalid NAL unit length size " + lengthSize);
        }
        var end = Math.min(length, data.length);
        var out = new ByteArrayOutputStream(end + 64);
        for (var parameterSet : parameterSets) {
            out.writeBytes(START_CODE);
            out.writeBytes(parameterSet);
        }
        var at = 0;
        while (at + lengthSize <= end) {
            var size = 0L;
            for (var index = 0; index < lengthSize; index++) {
                size = size << 8 | (data[at + index] & 0xFF);
            }
            at += lengthSize;
            if (size == 0 || size > end - at) {
                break;
            }
            out.writeBytes(START_CODE);
            out.write(data, at, (int) size);
            at += (int) size;
        }
        return out.toByteArray();
    }
}
