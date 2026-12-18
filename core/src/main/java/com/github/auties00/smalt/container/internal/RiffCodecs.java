package com.github.auties00.smalt.container.internal;

import com.github.auties00.smalt.internal.io.ByteArrays;
import com.github.auties00.smalt.track.Codec;

import java.util.Locale;

/**
 * Maps the compression FourCCs of the Video for Windows codecs that Matroska ({@code V_MS/VFW/FOURCC}) and QuickTime
 * sample entries carry to {@link Codec}s, and builds the {@code BITMAPINFOHEADER} that configures them.
 */
public final class RiffCodecs {
    private RiffCodecs() {
        throw new AssertionError();
    }

    /**
     * Maps the FourCC of a Video for Windows codec whose configuration is the {@code BITMAPINFOHEADER}: the lossless
     * codecs (Huffyuv, Ut Video, MagicYUV, Lagarith), On2 VP3, VP4 and VP6, Cinepak, Microsoft RLE (including the
     * {@code BI_RLE8} and {@code BI_RLE4} compressions, numbers 1 and 2), Microsoft Video 1, Canopus HQ, HQA and
     * HQX, Microsoft MPEG-4 v1 to v3 (with the DivX ;-) 3 FourCCs), Windows Media Video 7 and 8, Windows Media Video
     * 9 Image (both versions) and Intel H.263.
     *
     * @param fourCc the FourCC, any case
     * @return the codec, {@link Codec#UNKNOWN_VIDEO} when it is none of those
     */
    public static Codec legacyVideo(String fourCc) {
        return switch (fourCc.toUpperCase(Locale.ROOT)) {
            case "HFYU", "FFVH" -> Codec.HUFFYUV;
            case "ULRG", "ULRA", "ULY0", "ULY2", "ULY4", "ULH0", "ULH2", "ULH4", "UQY0", "UQY2", "UQRG", "UQRA",
                 "UMY2", "UMY4", "UMH2", "UMH4", "UMRG", "UMRA" -> Codec.UTVIDEO;
            case "MAGY", "M8RG", "M8RA", "M8G0", "M8Y0", "M8Y2", "M8Y4", "M8YA" -> Codec.MAGICYUV;
            case "LAGS" -> Codec.LAGARITH;
            case "VP30", "VP31" -> Codec.VP3;
            case "VP40" -> Codec.VP4;
            case "VP60", "VP61", "VP62", "VP6F", "FLV4", "VP6A" -> Codec.VP6;
            case "CVID" -> Codec.CINEPAK;
            case "MRLE", "\u0001\0\0\0", "\u0002\0\0\0" -> Codec.MSRLE;
            case "MSVC", "CRAM", "WHAM" -> Codec.MSVIDEO1;
            case "CUVC" -> Codec.CANOPUS_HQ;
            case "CHQX" -> Codec.CANOPUS_HQX;
            case "MPG4", "MP41" -> Codec.MSMPEG4V1;
            case "MP42", "DIV2" -> Codec.MSMPEG4V2;
            case "MP43", "DIV3", "DIV4", "DIV5", "DIV6", "AP41", "COL0", "COL1", "MPG3" -> Codec.MSMPEG4V3;
            case "WMV1" -> Codec.WMV1;
            case "WMV2" -> Codec.WMV2;
            case "WMVP" -> Codec.WMV3_IMAGE;
            case "WVP2" -> Codec.VC1_IMAGE;
            case "I263" -> Codec.INTEL_H263;
            default -> Codec.UNKNOWN_VIDEO;
        };
    }

    /**
     * Returns whether the configuration of a video codec is the stream's {@code BITMAPINFOHEADER} with what follows
     * it, which AVI and Matroska ({@code V_MS/VFW/FOURCC}) store whole: the codecs {@link #legacyVideo} maps.
     *
     * @param codec the codec of the stream
     * @return whether its configuration is a {@code BITMAPINFOHEADER}
     */
    public static boolean configuredByBitmapInfo(Codec codec) {
        return switch (codec) {
            case HUFFYUV, UTVIDEO, MAGICYUV, LAGARITH, VP3, VP4, VP6, CINEPAK, MSRLE, MSVIDEO1, CANOPUS_HQ,
                 CANOPUS_HQX, MSMPEG4V1, MSMPEG4V2, MSMPEG4V3, WMV1, WMV2, WMV3_IMAGE, VC1_IMAGE, INTEL_H263 -> true;
            default -> false;
        };
    }

    /**
     * Builds a {@code BITMAPINFOHEADER} followed by its palette, for the configuration of a codec
     * {@link #configuredByBitmapInfo configured by one} that a container without bitmap headers carries.
     *
     * @param fourCc the compression FourCC
     * @param width the picture width in pixels
     * @param height the picture height in pixels
     * @param bitCount the bits per pixel
     * @param palette the palette as {@code 0xAARRGGBB} entries, or {@code null}
     * @return the header and the palette as {@code RGBQUAD} entries
     */
    public static byte[] bitmapInfo(String fourCc, int width, int height, int bitCount, int[] palette) {
        var colors = palette == null ? 0 : palette.length;
        var header = new byte[40 + 4 * colors];
        ByteArrays.put32le(header, 0, 40);
        ByteArrays.put32le(header, 4, width);
        ByteArrays.put32le(header, 8, height);
        ByteArrays.put16le(header, 12, 1);
        ByteArrays.put16le(header, 14, bitCount);
        var name = fourCc.getBytes(java.nio.charset.StandardCharsets.ISO_8859_1);
        System.arraycopy(name, 0, header, 16, 4);
        ByteArrays.put32le(header, 32, colors);
        for (var i = 0; i < colors; i++) {
            header[40 + 4 * i] = (byte) palette[i];
            header[41 + 4 * i] = (byte) (palette[i] >>> 8);
            header[42 + 4 * i] = (byte) (palette[i] >>> 16);
        }
        return header;
    }

}
