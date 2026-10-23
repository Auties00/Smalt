package com.github.auties00.smalt.container.internal;

import com.github.auties00.smalt.internal.codec.Vc1Configs;
import com.github.auties00.smalt.internal.io.ByteArrays;
import com.github.auties00.smalt.track.Codec;
import com.github.auties00.smalt.track.VideoTrack;

import java.util.Locale;

/**
 * Maps the video FourCCs of AVI and ASF streams to {@link Codec}s and back: the compression FourCC of a
 * {@code BITMAPINFOHEADER}, or the handler FourCC of an AVI stream header.
 */
public final class RiffCodecs {
    private RiffCodecs() {
        throw new AssertionError();
    }

    /**
     * Maps a video FourCC.
     *
     * @param fourCc the FourCC, any case
     * @return the codec, {@link Codec#UNKNOWN_VIDEO} when unrecognized
     */
    public static Codec video(String fourCc) {
        if (DvTags.riff(fourCc)) {
            return Codec.DV;
        }
        return switch (fourCc.toUpperCase(Locale.ROOT)) {
            case "H264", "X264", "AVC1", "DAVC", "SMV2", "VSSH" -> Codec.H264;
            case "HEVC", "H265", "HVC1", "HEV1", "X265" -> Codec.HEVC;
            case "XVID", "DIVX", "DX50", "FMP4", "MP4V", "MP4S", "M4S2", "3IV2", "RMP4", "SMP4", "UMP4", "XVIX", "BLZ0",
                 "DXGM", "EM4A", "EPHV", "FVFW", "GEOV", "HDX4", "SEDG", "WV1F", "DIGI", "INMC", "PVMM", "M4CC",
                 "SN40", "UNDF", "WAWV", "ZMP4", "DMK2", "DM4V", "QMP4" -> Codec.MPEG4_PART2;
            case "MJPG", "AVRN", "LJPG", "JPGL", "AVDJ", "DMB1", "MJLS", "ACDV", "QIVG", "SLMJ", "CJPG", "IJPG" ->
                    Codec.MJPEG;
            case "MJ2C", "MJP2", "LJ2C", "LJ2K", "IPJ2", "AVJ2" -> Codec.JPEG2000;
            case "H263", "S263", "U263", "X263", "M263", "L263", "VX1K", "ZYGO", "VIV1", "T263", "LSVX" -> Codec.H263;
            case "FLV1" -> Codec.FLV1;
            case "VP80" -> Codec.VP8;
            case "VP90" -> Codec.VP9;
            case "AV01" -> Codec.AV1;
            case "FFV1" -> Codec.FFV1;
            case "MPNG", "PNG1", "PNG " -> Codec.PNG;
            case "TIFF" -> Codec.TIFF;
            case "CFHD" -> Codec.CFHD;
            case "ICOD" -> Codec.AIC;
            case "PXLT" -> Codec.PIXLET;
            case "NLC1" -> Codec.NOTCHLC;
            case "HAP1", "HAP5", "HAPY", "HAPM", "HAPA", "HAP7", "HAPH" -> Codec.HAP;
            case "WMV3", "WVC1", "WMVA" -> Codec.VC1;
            case "MPG1", "PIM1", "MPEG" -> Codec.MPEG1_VIDEO;
            case "MPG2", "PIM2", "MMES", "LMP2", "SLIF", "HDV1", "HDV2", "HDV3", "MX3N", "MX3P", "MX4N", "MX4P",
                 "MX5N", "MX5P", "XDV1", "XDV2", "XDV3", "XDV4", "XDV5", "XDV6", "XDV7", "XDV8", "XDV9", "XDVA",
                 "XDVB", "XDVC", "XDVD", "XDVE", "XDVF", "XD51", "XD54", "XD55", "XD59", "XD5A", "XD5B", "XD5C",
                 "XD5D", "XD5E", "XD5F", "EM2V", "M701", "DVR ", "MPGV" -> Codec.MPEG2_VIDEO;
            default -> legacyVideo(fourCc);
        };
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
     * Returns whether a configuration is a {@code BITMAPINFOHEADER}: at least 40 bytes, whose size field is at least
     * 40 and at most the configuration's length.
     *
     * @param config the configuration, or {@code null}
     * @return whether it is one
     */
    public static boolean isBitmapInfo(byte[] config) {
        if (config == null || config.length < 40) {
            return false;
        }
        var size = (config[0] & 0xFFL) | (config[1] & 0xFFL) << 8 | (config[2] & 0xFFL) << 16
                | (config[3] & 0xFFL) << 24;
        return size >= 40 && size <= config.length;
    }

    /**
     * Returns the FourCC AVI stores for a video codec.
     *
     * @param codec the video codec
     * @return the FourCC, or {@code null} when AVI cannot carry it; for VC-1 that of the advanced profile, which
     * {@link #videoFourCc(VideoTrack)} refines by the track's configuration, for uncompressed video {@code DIB }
     */
    public static String videoFourCc(Codec codec) {
        return switch (codec) {
            case MJPEG -> "MJPG";
            case JPEG2000 -> "MJ2C";
            case MPEG4_PART2 -> "FMP4";
            case H264 -> "H264";
            case HEVC -> "HEVC";
            case H263 -> "H263";
            case FLV1 -> "FLV1";
            case VP8 -> "VP80";
            case VP9 -> "VP90";
            case AV1 -> "AV01";
            case FFV1 -> "FFV1";
            case PNG -> "MPNG";
            case CFHD -> "CFHD";
            case AIC -> "icod";
            case PIXLET -> "pxlt";
            case NOTCHLC -> "nlc1";
            case HAP -> "Hap1";
            case MPEG1_VIDEO -> "mpg1";
            case MPEG2_VIDEO -> "mpg2";
            case DV -> "dvsd";
            case VC1 -> "WVC1";
            case RAW_VIDEO -> "DIB ";
            case HUFFYUV -> "HFYU";
            case UTVIDEO -> "ULRG";
            case MAGICYUV -> "MAGY";
            case LAGARITH -> "LAGS";
            case VP3 -> "VP31";
            case VP4 -> "VP40";
            case VP6 -> "VP62";
            case CINEPAK -> "cvid";
            case MSRLE -> "mrle";
            case MSVIDEO1 -> "CRAM";
            case CANOPUS_HQ -> "CUVC";
            case CANOPUS_HQX -> "CHQX";
            case MSMPEG4V1 -> "MPG4";
            case MSMPEG4V2 -> "MP42";
            case MSMPEG4V3 -> "MP43";
            case WMV1 -> "WMV1";
            case WMV2 -> "WMV2";
            case WMV3_IMAGE -> "WMVP";
            case VC1_IMAGE -> "WVP2";
            case INTEL_H263 -> "I263";
            default -> null;
        };
    }

    /**
     * Returns the FourCC AVI stores for a video track: that of {@link #videoFourCc(Codec)}, except {@code dvh1} for
     * DVCPRO HD, {@code WMV3} for VC-1 of the simple and main profiles, the compression of the configuration of the
     * codecs configured by a {@code BITMAPINFOHEADER}, and {@code VP6F} or {@code VP6A} for VP6 as FLV carries it.
     *
     * @param track the video track
     * @return the FourCC, or {@code null} when AVI cannot carry it
     */
    public static String videoFourCc(VideoTrack track) {
        var config = track.codecConfig().orElse(null);
        return switch (track.codec()) {
            case DV -> DvTags.riffFourCc(track.width());
            case VC1 -> config == null ? videoFourCc(Codec.VC1) : Vc1Configs.fourCc(config);
            case VP6 -> config != null && config.length == 4 && config[0] == 'V' && config[1] == 'P' && config[2] == '6'
                    ? new String(config, java.nio.charset.StandardCharsets.ISO_8859_1)
                    : isBitmapInfo(config) ? bitmapFourCc(config) : videoFourCc(Codec.VP6);
            default -> configuredByBitmapInfo(track.codec()) && isBitmapInfo(config) ? bitmapFourCc(config)
                    : videoFourCc(track.codec());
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

    /**
     * Returns the compression FourCC of a {@code BITMAPINFOHEADER}.
     *
     * @param bitmapInfo the header, at least 40 bytes
     * @return the FourCC
     */
    public static String bitmapFourCc(byte[] bitmapInfo) {
        return new String(bitmapInfo, 16, 4, java.nio.charset.StandardCharsets.ISO_8859_1);
    }
}
