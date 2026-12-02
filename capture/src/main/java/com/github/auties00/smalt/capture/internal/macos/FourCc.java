package com.github.auties00.smalt.capture.internal.macos;

import com.github.auties00.smalt.capture.CameraPixelFormat;

import java.util.Objects;

/**
 * Converts between four-character codes ({@code OSType}) and their text.
 *
 * <p>A four-character code packs four ASCII characters big-endian into 32 bits, so
 * {@code '420v'} is {@code 0x34323076}.
 */
final class FourCc {
    /**
     * {@code kCVPixelFormatType_420YpCbCr8BiPlanarVideoRange} ({@code CVPixelBuffer.h}): NV12,
     * luma in 16..235 and chroma in 16..240.
     */
    static final int NV12_VIDEO_RANGE = of("420v");

    /**
     * {@code kCVPixelFormatType_420YpCbCr8BiPlanarFullRange} ({@code CVPixelBuffer.h}): NV12 with
     * full-range samples.
     */
    static final int NV12_FULL_RANGE = of("420f");

    /**
     * {@code kCVPixelFormatType_420YpCbCr8Planar}: planar Y, Cb, Cr at 4:2:0.
     */
    static final int PLANAR_420 = of("y420");

    /**
     * {@code kCVPixelFormatType_422YpCbCr8}: packed {@code Cb Y0 Cr Y1}.
     */
    static final int UYVY = of("2vuy");

    /**
     * {@code kCVPixelFormatType_422YpCbCr8_yuvs}: packed {@code Y0 Cb Y1 Cr}.
     */
    static final int YUYV = of("yuvs");

    /**
     * {@code kCVPixelFormatType_32BGRA} ({@code CVPixelBuffer.h}): packed 8-bit B, G, R, A.
     */
    static final int BGRA = of("BGRA");

    /**
     * {@code kCVPixelFormatType_420YpCbCr10BiPlanarVideoRange}: 10-bit biplanar 4:2:0, limited range.
     */
    static final int X420_VIDEO_RANGE = of("x420");

    /**
     * {@code kCMVideoCodecType_H264}: H.264 in length-prefixed NAL units.
     */
    static final int H264 = of("avc1");

    /**
     * {@code kCMVideoCodecType_HEVC}: HEVC in length-prefixed NAL units.
     */
    static final int HEVC = of("hvc1");

    /**
     * {@code kCMVideoCodecType_HEVC} as tagged when parameter sets may sit in the samples.
     */
    static final int HEVC_IN_BAND = of("hev1");

    /**
     * Prevents instantiation.
     */
    private FourCc() {
        throw new AssertionError();
    }

    /**
     * Packs four ASCII characters into a code.
     *
     * @param text the four characters
     * @return the code
     * @throws NullPointerException if {@code text} is {@code null}
     * @throws IllegalArgumentException if {@code text} is not four ASCII characters
     */
    static int of(String text) {
        Objects.requireNonNull(text, "text");
        if (text.length() != 4) {
            throw new IllegalArgumentException("a four-character code needs four characters: " + text);
        }
        var code = 0;
        for (var i = 0; i < 4; i++) {
            var c = text.charAt(i);
            if (c > 0x7F) {
                throw new IllegalArgumentException("not an ASCII four-character code: " + text);
            }
            code = (code << 8) | c;
        }
        return code;
    }

    /**
     * Returns the family of a pixel format or codec a camera format reports.
     *
     * @param code the {@code CMFormatDescription} media subtype
     * @return the family, or {@code null} for a code outside the families
     */
    static CameraPixelFormat family(int code) {
        return switch (toString(code)) {
            case "'420v'", "'420f'", "'y420'", "'f420'" -> CameraPixelFormat.YUV420;
            case "'2vuy'", "'yuvs'", "'yuv2'" -> CameraPixelFormat.YUV422;
            case "'x420'", "'xf20'" -> CameraPixelFormat.YUV420_HIGH_DEPTH;
            case "'BGRA'", "'ARGB'", "'RGBA'", "'24RG'", "'24BG'" -> CameraPixelFormat.RGB;
            case "'L008'" -> CameraPixelFormat.GRAY;
            case "'L010'", "'L016'" -> CameraPixelFormat.GRAY_HIGH_DEPTH;
            case "'dmb1'", "'jpeg'" -> CameraPixelFormat.MJPEG;
            case "'avc1'" -> CameraPixelFormat.H264;
            case "'hvc1'", "'hev1'" -> CameraPixelFormat.HEVC;
            default -> null;
        };
    }

    /**
     * Renders a code as text.
     *
     * @return the four characters in quotes when they are printable ASCII, else the code in
     * hexadecimal
     */
    static String toString(int code) {
        var text = new StringBuilder(6).append('\'');
        for (var shift = 24; shift >= 0; shift -= 8) {
            var c = (code >>> shift) & 0xFF;
            if (c < 0x20 || c > 0x7E) {
                return String.format("0x%08x", code);
            }
            text.append((char) c);
        }
        return text.append('\'').toString();
    }
}
