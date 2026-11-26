package com.github.auties00.smalt.video.h264.encoder.internal;

import com.github.auties00.smalt.internal.sei.MetadataSei;
import com.github.auties00.smalt.video.FrameSideData;

import java.io.ByteArrayOutputStream;

/**
 * Builds the SEI NAL unit that carries the side data of a frame, which the engines place before the first slice of
 * the frame's access unit: its closed captions as {@code user_data_registered_itu_t_t35} messages, each an ATSC A/72
 * {@code GA94} caption data structure of at most 31 {@code cc_data} constructs, then its HDR10+ metadata, active
 * format and bar data as further registered user data messages.
 */
final class PictureSei {
    /**
     * The most {@code cc_data} constructs one caption data structure holds ({@code cc_count} has five bits).
     */
    private static final int MAX_CONSTRUCTS = 31;

    /**
     * The {@code payloadType} of registered user data.
     */
    private static final int USER_DATA_REGISTERED = 4;

    private PictureSei() {
        throw new AssertionError();
    }

    /**
     * Builds the SEI NAL unit of a frame's side data, header included, with emulation prevention.
     *
     * @param side the side data of the frame, or {@code null} for none
     * @return the escaped NAL unit, or {@code null} when the side data holds nothing the unit carries
     */
    static byte[] unit(FrameSideData side) {
        if (side == null) {
            return null;
        }
        var ccData = side.closedCaptions().orElse(null);
        var count = ccData == null ? 0 : ccData.length / 3;
        var payloads = MetadataSei.payloads(side, false);
        if (count == 0 && payloads.isEmpty()) {
            return null;
        }
        var rbsp = new ByteArrayOutputStream();
        for (var first = 0; first < count; first += MAX_CONSTRUCTS) {
            var chunk = Math.min(MAX_CONSTRUCTS, count - first);
            var payload = new ByteArrayOutputStream(11 + chunk * 3);
            payload.writeBytes(new byte[]{(byte) 0xB5, 0x00, 0x31, 'G', 'A', '9', '4', 0x03, (byte) (0xC0 | chunk),
                    (byte) 0xFF});
            payload.write(ccData, first * 3, chunk * 3);
            payload.write(0xFF);
            message(rbsp, USER_DATA_REGISTERED, payload.toByteArray());
        }
        for (var payload : payloads) {
            message(rbsp, payload.type(), payload.payload());
        }
        rbsp.write(0x80);
        var body = rbsp.toByteArray();
        var out = new ByteArrayOutputStream(body.length + 8);
        out.write(0x06);
        var zeros = 0;
        for (var value : body) {
            if (zeros >= 2 && (value & 0xFF) <= 3) {
                out.write(3);
                zeros = 0;
            }
            out.write(value);
            zeros = value == 0 ? zeros + 1 : 0;
        }
        return out.toByteArray();
    }

    /**
     * Appends one SEI message: its type and size coded as runs of 0xFF bytes and a final byte, then its payload.
     *
     * @param rbsp receives the message
     * @param type the {@code payloadType}
     * @param payload the message bytes that follow the size
     */
    private static void message(ByteArrayOutputStream rbsp, int type, byte[] payload) {
        for (var value = type; ; value -= 255) {
            if (value < 255) {
                rbsp.write(value);
                break;
            }
            rbsp.write(255);
        }
        for (var value = payload.length; ; value -= 255) {
            if (value < 255) {
                rbsp.write(value);
                break;
            }
            rbsp.write(255);
        }
        rbsp.writeBytes(payload);
    }
}
