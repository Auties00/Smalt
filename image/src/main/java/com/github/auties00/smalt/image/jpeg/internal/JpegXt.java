/* Ports the JPEG XT profile B decoder of Trellis Management's ISO/IEC 18477-7 reference software
   (xdp_format/decoder.c, xdp_format/xdp_jpeg_hdr.h, common/common.c, common/checksum.c, common/jpeg_io.c),
   Copyright (c) 2006-2016 Trellis Management Co. Ltd., BSD License; and the JPEG-HDR decoder of Dolby
   Laboratories' ISO/IEC 18477-2 sample code (JPEG_HDR/src/jh_decoder.c, jh_color.c, include/jh_helpers.h,
   jh_trc_data.h), Copyright (c) 2012-2015 ISO, BSD License. Modified for Smalt. */
package com.github.auties00.smalt.image.jpeg.internal;

import com.github.auties00.smalt.MediaLimits;
import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.image.ChannelFloatPicture;
import com.github.auties00.smalt.image.Chromaticity;
import com.github.auties00.smalt.image.PixelLayout;
import com.github.auties00.smalt.image.color.ColorProfile;
import com.github.auties00.smalt.internal.limits.LimitChecks;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Decodes the high dynamic range image of a JPEG XT file from its backward-compatible base layer and the
 * extension layer its {@code APP11} segments carry.
 *
 * <p>Two codings are decoded:
 * <ul>
 * <li>ISO/IEC 18477-2 (JPEG-HDR): {@code APP11} segments of identifier {@code DD}, a parameter segment (format
 * version 2.1) holding the text header of {@code <tag=value>} fields and residual segments holding, in segment number
 * order, a JPEG image of the log luminance ratio and the chroma residuals. Each pixel is
 * {@code ratio(Y) * (RGB + residual(Cb, Cr) * (lum(RGB) + nf))}, with {@code RGB} the base pixel linearized by the
 * {@code bga} table and mapped by the {@code csb} matrix, clamped at zero.</li>
 * <li>ISO/IEC 18477-7 profile B: JPEG XT boxes (ISO/IEC 18477-3) in {@code APP11} segments of identifier {@code JP},
 * a file type box compatible with {@code xrxd}, a merging specification box ({@code SPEC}) of parametric curves,
 * point transformations, floating-point matrices and the output conversion, and residual boxes ({@code RESI})
 * holding the residual JPEG image. Each pixel is {@code base / (residual + epsilon) * exposure}, the base
 * linearized by its curve (and mapped to XYZ by its matrix when the file has one), the residual by a power curve
 * scaled into its range.</li>
 * </ul>
 * The segments of one box (the same box type and instance number) join in packet sequence order. A box checksum
 * ({@code LCHK}) is checked against the Fletcher-16 checksum of the base layer's entropy-coded data, so a base
 * layer edited without its extension is rejected rather than merged with a residual it no longer matches.
 *
 * <p>The base and residual layers decode as libjpeg decodes them to 8-bit samples: subsampled chroma upsampled with
 * the triangle filter and YCbCr converted with libjpeg's integer tables; the residual of a JPEG-HDR file is kept
 * as Y'CbCr. The arithmetic is single precision, in the order of the reference decoders, so the output matches
 * theirs up to the rounding of their {@code powf}.
 */
public final class JpegXt {
    /**
     * The {@code APP11} marker.
     */
    private static final int APP11 = 0xEB;

    /**
     * The box type of a JUMBF superbox (ISO/IEC 19566-5), carried in the same segments as metadata, not as a layer.
     */
    private static final int JUMB = type("jumb");

    /**
     * The box types of profile B.
     */
    private static final int FTYP = type("ftyp");
    private static final int LCHK = type("LCHK");
    private static final int SPEC = type("SPEC");
    private static final int RESI = type("RESI");
    private static final int CURV = type("CURV");
    private static final int FTRX = type("FTRX");
    private static final int LPTS = type("LPTS");
    private static final int DPTS = type("DPTS");
    private static final int RPTS = type("RPTS");
    private static final int OCON = type("OCON");

    /**
     * The compatibility code of profile B in the file type box.
     */
    private static final int PROFILE_B = type("xrxd");

    /**
     * The JPEG-HDR format version the decoder reads, 2.1.
     */
    private static final int HDR_MAJOR = 2;
    private static final int HDR_MINOR = 1;

    /**
     * The smallest luminance of a JPEG-HDR base pixel, {@code exp(-10 ln 10)}.
     */
    private static final float MIN_LUMINANCE = (float) StrictMath.exp(-(float) (10 * StrictMath.log(10)));

    /**
     * The value below which a JPEG-HDR parameter counts as zero.
     */
    private static final float MIN_FLOAT = 0.000001f;

    /**
     * The default {@code bga} table of JPEG-HDR: the sRGB transfer function sampled at the 256 code values.
     */
    private static final float[] DEFAULT_BGA = {
            0.00000000e+00f, 3.03526991e-04f, 6.07053982e-04f, 9.10580973e-04f,
            1.21410796e-03f, 1.51763496e-03f, 1.82116195e-03f, 2.12468882e-03f,
            2.42821593e-03f, 2.73174304e-03f, 3.03526991e-03f, 3.34653561e-03f,
            3.67650692e-03f, 4.02471703e-03f, 4.39144205e-03f, 4.77695325e-03f,
            5.18151699e-03f, 5.60539169e-03f, 6.04883255e-03f, 6.51209103e-03f,
            6.99541019e-03f, 7.49903172e-03f, 8.02319217e-03f, 8.56812485e-03f,
            9.13405698e-03f, 9.72121768e-03f, 1.03298230e-02f, 1.09600937e-02f,
            1.16122449e-02f, 1.22864870e-02f, 1.29830306e-02f, 1.37020806e-02f,
            1.44438436e-02f, 1.52085144e-02f, 1.59962922e-02f, 1.68073755e-02f,
            1.76419523e-02f, 1.85002182e-02f, 1.93823613e-02f, 2.02885624e-02f,
            2.12190095e-02f, 2.21738834e-02f, 2.31533647e-02f, 2.41576303e-02f,
            2.51868572e-02f, 2.62412224e-02f, 2.73208916e-02f, 2.84260381e-02f,
            2.95568332e-02f, 3.07134409e-02f, 3.18960287e-02f, 3.31047624e-02f,
            3.43398079e-02f, 3.56013142e-02f, 3.68894450e-02f, 3.82043645e-02f,
            3.95462364e-02f, 4.09151986e-02f, 4.23114114e-02f, 4.37350273e-02f,
            4.51862030e-02f, 4.66650836e-02f, 4.81718220e-02f, 4.97065634e-02f,
            5.12694679e-02f, 5.28606549e-02f, 5.44802807e-02f, 5.61284944e-02f,
            5.78054339e-02f, 5.95112406e-02f, 6.12460710e-02f, 6.30100295e-02f,
            6.48032799e-02f, 6.66259527e-02f, 6.84781820e-02f, 7.03601092e-02f,
            7.22718611e-02f, 7.42135793e-02f, 7.61853904e-02f, 7.81874284e-02f,
            8.02198276e-02f, 8.22827145e-02f, 8.43762159e-02f, 8.65004659e-02f,
            8.86556059e-02f, 9.08417329e-02f, 9.30589810e-02f, 9.53074843e-02f,
            9.75873619e-02f, 9.98987406e-02f, 1.02241747e-01f, 1.04616493e-01f,
            1.07023112e-01f, 1.09461717e-01f, 1.11932434e-01f, 1.14435382e-01f,
            1.16970673e-01f, 1.19538434e-01f, 1.22138798e-01f, 1.24771841e-01f,
            1.27437696e-01f, 1.30136490e-01f, 1.32868335e-01f, 1.35633349e-01f,
            1.38431624e-01f, 1.41263306e-01f, 1.44128487e-01f, 1.47027284e-01f,
            1.49959803e-01f, 1.52926162e-01f, 1.55926466e-01f, 1.58960864e-01f,
            1.62029400e-01f, 1.65132225e-01f, 1.68269396e-01f, 1.71441093e-01f,
            1.74647391e-01f, 1.77888408e-01f, 1.81164235e-01f, 1.84474990e-01f,
            1.87820762e-01f, 1.91201672e-01f, 1.94617808e-01f, 1.98069304e-01f,
            2.01556236e-01f, 2.05078706e-01f, 2.08636850e-01f, 2.12230727e-01f,
            2.15860531e-01f, 2.19526231e-01f, 2.23227978e-01f, 2.26965889e-01f,
            2.30740070e-01f, 2.34550655e-01f, 2.38397658e-01f, 2.42281199e-01f,
            2.46201396e-01f, 2.50158370e-01f, 2.54152179e-01f, 2.58182913e-01f,
            2.62250721e-01f, 2.66355664e-01f, 2.70497859e-01f, 2.74677366e-01f,
            2.78894335e-01f, 2.83148795e-01f, 2.87440896e-01f, 2.91770697e-01f,
            2.96138316e-01f, 3.00543845e-01f, 3.04987371e-01f, 3.09468955e-01f,
            3.13988745e-01f, 3.18546832e-01f, 3.23143244e-01f, 3.27778131e-01f,
            3.32451582e-01f, 3.37163657e-01f, 3.41914445e-01f, 3.46704096e-01f,
            3.51532698e-01f, 3.56400251e-01f, 3.61306876e-01f, 3.66252691e-01f,
            3.71237785e-01f, 3.76262218e-01f, 3.81326109e-01f, 3.86429518e-01f,
            3.91572565e-01f, 3.96755308e-01f, 4.01977867e-01f, 4.07240301e-01f,
            4.12542701e-01f, 4.17885154e-01f, 4.23267752e-01f, 4.28690553e-01f,
            4.34153706e-01f, 4.39657241e-01f, 4.45201248e-01f, 4.50785846e-01f,
            4.56411064e-01f, 4.62077051e-01f, 4.67783839e-01f, 4.73531544e-01f,
            4.79320228e-01f, 4.85149980e-01f, 4.91020888e-01f, 4.96933043e-01f,
            5.02886593e-01f, 5.08881450e-01f, 5.14917791e-01f, 5.20995677e-01f,
            5.27115226e-01f, 5.33276498e-01f, 5.39479613e-01f, 5.45724571e-01f,
            5.52011490e-01f, 5.58340490e-01f, 5.64711630e-01f, 5.71124911e-01f,
            5.77580512e-01f, 5.84078491e-01f, 5.90618908e-01f, 5.97201884e-01f,
            6.03827417e-01f, 6.10495627e-01f, 6.17206633e-01f, 6.23960435e-01f,
            6.30757213e-01f, 6.37596965e-01f, 6.44479752e-01f, 6.51405692e-01f,
            6.58374846e-01f, 6.65387332e-01f, 6.72443211e-01f, 6.79542542e-01f,
            6.86685443e-01f, 6.93871915e-01f, 7.01102018e-01f, 7.08375931e-01f,
            7.15693653e-01f, 7.23055243e-01f, 7.30460882e-01f, 7.37910569e-01f,
            7.45404363e-01f, 7.52942324e-01f, 7.60524631e-01f, 7.68151283e-01f,
            7.75822341e-01f, 7.83537924e-01f, 7.91298032e-01f, 7.99102843e-01f,
            8.06952357e-01f, 8.14846694e-01f, 8.22785854e-01f, 8.30769956e-01f,
            8.38799119e-01f, 8.46873283e-01f, 8.54992688e-01f, 8.63157272e-01f,
            8.71367216e-01f, 8.79622340e-01f, 8.87923181e-01f, 8.96269381e-01f,
            9.04661357e-01f, 9.13098693e-01f, 9.21582043e-01f, 9.30110872e-01f,
            9.38685894e-01f, 9.47306573e-01f, 9.55973506e-01f, 9.64686275e-01f,
            9.73445475e-01f, 9.82250571e-01f, 9.91102219e-01f, 1.00000000e+00f
    };

    /**
     * The default {@code csb} matrix of JPEG-HDR, the identity.
     */
    private static final float[] DEFAULT_CSB = {1, 0, 0, 0, 1, 0, 0, 0, 1};

    /**
     * The fields of a JPEG-HDR header, in the reference's table order.
     */
    private enum Field {
        LN0("ln0", 1, false), LN1("ln1", 1, false), S2N("s2n", 1, false), CB0("cb0", 1, true), CB1("cb1", 1, true),
        CR0("cr0", 1, true), CR1("cr1", 1, true), NF("nf", 1, true), RIQ("riq", 256, false), SWB("swb", 3, false),
        SPR("spr", 9, false), CF("cf", 1, false), CSB("csb", 9, false), BGA("bga", 256, false),
        CKB("ckb", 1, false), CSR("csr", 9, false), CST("cst", 9, false);

        /**
         * The tag.
         */
        final String tag;

        /**
         * The number of values, 1 for a scalar.
         */
        final int count;

        /**
         * Whether the header must hold the field.
         */
        final boolean required;

        Field(String tag, int count, boolean required) {
            this.tag = tag;
            this.count = count;
            this.required = required;
        }
    }

    /**
     * The high dynamic range image of a file.
     *
     * @param picture the linear-light samples: gray, or RGB
     * @param profile the color space of the samples
     */
    public record Hdr(ChannelFloatPicture picture, ColorProfile profile) {
    }

    /**
     * A marker segment before the first scan.
     *
     * @param marker the marker code
     * @param offset the index of the payload, after the length field
     * @param length the length of the payload
     */
    private record Segment(int marker, int offset, int length) {
    }

    /**
     * A part of a JPEG XT box.
     *
     * @param sequence the packet sequence number
     * @param offset the index of the part's bytes
     * @param length the number of bytes
     */
    private record Part(long sequence, int offset, int length) {
    }

    /**
     * The decoded samples of a layer.
     *
     * @param width the width in pixels
     * @param height the height in pixels
     * @param channels 1 or 3
     * @param samples the interleaved samples
     */
    private record Layer(int width, int height, int channels, byte[] samples) {
    }

    /**
     * A parametric curve of profile B.
     *
     * @param e the rounding parameter
     * @param p1 the first parameter
     * @param p2 the second parameter
     * @param p3 the third parameter
     */
    private record Curve(int e, float p1, float p2, float p3) {
    }

    private JpegXt() {
        throw new AssertionError();
    }

    /**
     * Decodes the high dynamic range image of a JPEG XT file.
     *
     * @param data the file
     * @param limits the resource bounds
     * @return the image, or {@code null} when the file has no high dynamic range extension
     * @throws MediaException.Malformed if the file or its extension is invalid
     * @throws MediaException.Unsupported if the file has JPEG XT boxes of a profile or part other than profile B
     * @throws MediaException.LimitExceeded if a layer exceeds the limits
     * @throws MediaException if the content cannot be handled for another reason
     * @throws InterruptedException if the thread is interrupted
     */
    public static Hdr decode(byte[] data, MediaLimits limits)
            throws MediaException, InterruptedException {
        var segments = new ArrayList<Segment>();
        var scanData = headerSegments(data, segments);
        byte[] header = null;
        var noseg = 0;
        var residuals = new LinkedHashMap<Integer, Segment>();
        var boxes = new LinkedHashMap<Long, List<Part>>();
        for (var segment : segments) {
            if (segment.marker() != APP11 || segment.length() < 4) {
                continue;
            }
            var at = segment.offset();
            var length = segment.length();
            if (data[at] == 'D' && data[at + 1] == 'D' && data[at + 2] == 0 && data[at + 3] == 1 && length >= 8) {
                if ((data[at + 4] & 0xFF) != HDR_MAJOR || (data[at + 5] & 0xFF) != HDR_MINOR) {
                    throw new MediaException.Unsupported.Feature("jpeg-hdr version", "JPEG-HDR format version "
                            + (data[at + 4] & 0xFF) + "." + (data[at + 5] & 0xFF) + " is not supported, only 2.1");
                }
                noseg = (data[at + 6] & 0xFF) << 8 | (data[at + 7] & 0xFF);
                if (noseg == 0) {
                    throw new MediaException.Malformed("a JPEG-HDR parameter segment declares no residual segment");
                }
                var end = at + 8;
                while (end < at + length && data[end] != 0) {
                    end++;
                }
                header = Arrays.copyOfRange(data, at + 8, end);
            } else if (data[at] == 'D' && data[at + 1] == 'D' && data[at + 2] == 0 && data[at + 3] == 2
                    && length >= 6) {
                var number = (data[at + 4] & 0xFF) << 8 | (data[at + 5] & 0xFF);
                residuals.put(number, new Segment(APP11, at + 6, length - 6));
            } else if (data[at] == 'J' && data[at + 1] == 'P' && length >= 16) {
                addBoxPart(data, at, length, boxes);
            }
        }
        if (header != null) {
            var residual = join(data, residuals, noseg);
            return decodeJpegHdr(data, residual, new String(header, StandardCharsets.ISO_8859_1), limits);
        }
        if (boxes.isEmpty()) {
            return null;
        }
        var fileType = box(data, boxes, FTYP);
        if (!compatible(fileType)) {
            throw new MediaException.Unsupported.Feature("jpeg xt profile", "JPEG XT extension layers are decoded for "
                    + "ISO/IEC 18477-7 profile B only (file type compatible with xrxd), not for this file");
        }
        return decodeProfileB(data, boxes, scanData, limits);
    }

    /**
     * Collects the marker segments before the first scan.
     *
     * @param data the file
     * @param segments receives the segments
     * @return the index of the first scan's entropy-coded data, or {@code data.length} without a scan
     */
    private static int headerSegments(byte[] data, List<Segment> segments) throws MediaException.Malformed {
        if (data.length < 2 || (data[0] & 0xFF) != 0xFF || (data[1] & 0xFF) != 0xD8) {
            throw new MediaException.Malformed("not a JPEG stream: no SOI marker");
        }
        var position = 2;
        while (position + 1 < data.length) {
            if ((data[position] & 0xFF) != 0xFF) {
                position++;
                continue;
            }
            var marker = data[position + 1] & 0xFF;
            if (marker == 0xFF) {
                position++;
                continue;
            }
            position += 2;
            if (marker == 0x01 || marker >= 0xD0 && marker <= 0xD7 || marker == 0x00) {
                continue;
            }
            if (marker == 0xD9) {
                break;
            }
            if (position + 2 > data.length) {
                throw new MediaException.Malformed("a JPEG marker segment is truncated");
            }
            var length = (data[position] & 0xFF) << 8 | (data[position + 1] & 0xFF);
            if (length < 2 || position + length > data.length) {
                throw new MediaException.Malformed("a JPEG marker segment is truncated");
            }
            if (marker == 0xDA) {
                return position + length;
            }
            segments.add(new Segment(marker, position + 2, length - 2));
            position += length;
        }
        return data.length;
    }

    /**
     * Adds the part of a JPEG XT box an {@code APP11 JP} segment carries.
     *
     * @param data the file
     * @param at the index of the segment payload
     * @param length the length of the payload, at least 16
     * @param boxes the parts by box type and instance number
     */
    private static void addBoxPart(byte[] data, int at, int length, Map<Long, List<Part>> boxes)
            throws MediaException.Malformed {
        var instance = (data[at + 2] & 0xFF) << 8 | (data[at + 3] & 0xFF);
        var sequence = Integer.toUnsignedLong(read32(data, at + 4));
        var boxLength = Integer.toUnsignedLong(read32(data, at + 8));
        var type = read32(data, at + 12);
        if (type == JUMB) {
            return;
        }
        var header = 8;
        if (boxLength == 1) {
            header = 16;
        }
        if (length < 8 + header) {
            throw new MediaException.Malformed("a JPEG XT box header is truncated");
        }
        var key = (long) type << 16 | instance;
        boxes.computeIfAbsent(key, _ -> new ArrayList<>())
                .add(new Part(sequence, at + 8 + header, length - 8 - header));
    }

    /**
     * Returns the payload of a box, its parts joined in packet sequence order.
     *
     * @param data the file
     * @param boxes the parts by box type and instance number
     * @param type the box type
     * @return the payload of the first instance of that type, or {@code null} when there is none
     */
    private static byte[] box(byte[] data, Map<Long, List<Part>> boxes, int type) {
        for (var entry : boxes.entrySet()) {
            if ((int) (entry.getKey() >>> 16) != type) {
                continue;
            }
            var parts = new ArrayList<>(entry.getValue());
            parts.sort(Comparator.comparingLong(Part::sequence));
            var size = 0L;
            for (var part : parts) {
                size += part.length();
            }
            var payload = new byte[Math.toIntExact(size)];
            var at = 0;
            for (var part : parts) {
                System.arraycopy(data, part.offset(), payload, at, part.length());
                at += part.length();
            }
            return payload;
        }
        return null;
    }

    /**
     * Returns whether a file type box declares compatibility with profile B.
     *
     * @param fileType the payload of the file type box, or {@code null}
     * @return whether it lists {@code xrxd}
     */
    private static boolean compatible(byte[] fileType) {
        if (fileType == null) {
            return false;
        }
        for (var at = 8; at + 4 <= fileType.length; at += 4) {
            if (read32(fileType, at) == PROFILE_B) {
                return true;
            }
        }
        return false;
    }

    /**
     * Joins the residual segments of a JPEG-HDR file.
     *
     * @param data the file
     * @param residuals the residual segments by segment number
     * @param count the number of segments the parameter segment declares
     * @return the residual image
     */
    private static byte[] join(byte[] data, Map<Integer, Segment> residuals, int count)
            throws MediaException.Malformed {
        var size = 0L;
        for (var number = 0; number < count; number++) {
            var segment = residuals.get(number);
            if (segment == null) {
                throw new MediaException.Malformed("JPEG-HDR residual segment " + number + " of " + count
                        + " is missing");
            }
            size += segment.length();
        }
        var residual = new byte[Math.toIntExact(size)];
        var at = 0;
        for (var number = 0; number < count; number++) {
            var segment = residuals.get(number);
            System.arraycopy(data, segment.offset(), residual, at, segment.length());
            at += segment.length();
        }
        return residual;
    }

    /**
     * Decodes a layer to 8-bit samples.
     *
     * @param data the array holding the layer's codestream
     * @param offset the index of its SOI marker
     * @param length its length
     * @param rgb whether YCbCr is converted to RGB
     * @param limits the resource bounds
     * @return the samples
     */
    private static Layer layer(byte[] data, int offset, int length, boolean rgb, MediaLimits limits)
            throws MediaException
, InterruptedException {
        var reader = new JpegReader(data, offset, length, limits);
        var frame = reader.readHeaders();
        reader.checkSupported();
        if (reader.lossless() || frame.precision() != 8) {
            throw new MediaException.Unsupported.Feature("jpeg xt layer coding", "a JPEG XT layer must be an 8-bit "
                    + "sequential or progressive DCT image");
        }
        var colorSpace = reader.colorSpace();
        if (colorSpace != JpegColorSpace.GRAY && (rgb ? colorSpace != JpegColorSpace.YCBCR
                && colorSpace != JpegColorSpace.RGB : colorSpace != JpegColorSpace.YCBCR)) {
            throw new MediaException.Unsupported.Feature("jpeg xt layer color space", "a JPEG XT layer coded as "
                    + colorSpace + " is not supported");
        }
        var planes = reader.decodePlanes(0);
        var samples = JpegOutput.interleaved(planes, colorSpace, rgb, limits);
        return new Layer(planes.width(), planes.height(), colorSpace == JpegColorSpace.GRAY ? 1 : 3, samples);
    }

    /**
     * Checks that the residual layer matches the base layer and allocates the output.
     *
     * @param base the base layer
     * @param residual the residual layer
     * @param limits the resource bounds
     * @return the output picture
     */
    private static ChannelFloatPicture output(Layer base, Layer residual, MediaLimits limits)
            throws MediaException.Malformed, MediaException.LimitExceeded {
        if (base.width() != residual.width() || base.height() != residual.height()
                || base.channels() != residual.channels()) {
            throw new MediaException.Malformed("the residual layer of a JPEG XT file (" + residual.width() + "x"
                    + residual.height() + ", " + residual.channels() + " components) does not match its base layer ("
                    + base.width() + "x" + base.height() + ", " + base.channels() + " components)");
        }
        LimitChecks.checkPicture(limits, base.width(), base.height());
        LimitChecks.checkAllocation(limits, (long) base.width() * base.height() * base.channels() * 4);
        return ChannelFloatPicture.allocate(base.width(), base.height(),
                base.channels() == 1 ? PixelLayout.GRAY : PixelLayout.RGB);
    }

    /**
     * Decodes a JPEG-HDR (ISO/IEC 18477-2) file.
     *
     * @param data the file
     * @param residualImage the residual image
     * @param header the text header of the parameter segment
     * @param limits the resource bounds
     * @return the image
     */
    private static Hdr decodeJpegHdr(byte[] data, byte[] residualImage, String header, MediaLimits limits)
            throws MediaException
, InterruptedException {
        var values = parseHeader(header);
        var lnMin = values[Field.LN0.ordinal()][0];
        var lnMax = values[Field.LN1.ordinal()][0];
        var cbMin = values[Field.CB0.ordinal()][0];
        var cbMax = values[Field.CB1.ordinal()][0];
        var crMin = values[Field.CR0.ordinal()][0];
        var crMax = values[Field.CR1.ordinal()][0];
        var noiseFloor = values[Field.NF.ordinal()][0];
        if (!(lnMin <= 40 && lnMin >= -40 && lnMin != lnMax && lnMax <= 40 && lnMax >= -40
                && values[Field.S2N.ordinal()][0] >= 0
                && cbMin >= -10 && cbMin <= 10 && cbMin <= cbMax && cbMax >= -10 && cbMax <= 10
                && crMin >= -10 && crMin <= 10 && crMin <= crMax && crMax >= -10 && crMax <= 10
                && noiseFloor >= 0 && noiseFloor <= 1)) {
            throw new MediaException.Malformed("the JPEG-HDR header holds values out of range");
        }
        var csb = zero(values[Field.CSB.ordinal()]) ? DEFAULT_CSB : values[Field.CSB.ordinal()];
        var bga = zero(values[Field.BGA.ordinal()]) ? DEFAULT_BGA.clone() : values[Field.BGA.ordinal()];
        if (bga[0] < 1.e-7) {
            for (var index = 0; index < bga.length; index++) {
                bga[index] = bga[index] + 1f / (1 << 12);
            }
        }
        var ratio = values[Field.RIQ.ordinal()];
        if (values[Field.RIQ.ordinal()] == null) {
            ratio = new float[256];
            for (var index = 0; index < 256; index++) {
                ratio[index] = (float) StrictMath.pow(2, (index * (lnMax - lnMin)) / 255.0f + lnMin);
            }
        }
        var cbTable = new float[256];
        var crTable = new float[256];
        for (var index = 0; index < 256; index++) {
            cbTable[index] = (index * (cbMax - cbMin)) / 255.f + cbMin;
            crTable[index] = (index * (crMax - crMin)) / 255.f + crMin;
        }
        var csr = values[Field.CSR.ordinal()];
        var csrPresent = false;
        for (var value : csr) {
            if (Math.abs(value) >= MIN_FLOAT) {
                csrPresent = true;
                break;
            }
        }
        var luminance = csrPresent ? invert(csr) : null;
        var base = layer(data, 0, data.length, true, limits);
        var residual = layer(residualImage, 0, residualImage.length, false, limits);
        var picture = output(base, residual, limits);
        var pixels = picture.pixels();
        var b = base.samples();
        var s = residual.samples();
        var rgb = new float[3];
        var count = base.width() * base.height();
        if (base.channels() == 3) {
            for (var pixel = 0; pixel < count; pixel++) {
                var at = pixel * 3;
                var scaleRatio = ratio[s[at] & 0xFF];
                baseToHdr(bga, csb, b[at] & 0xFF, b[at + 1] & 0xFF, b[at + 2] & 0xFF, rgb);
                var scale = luminance(rgb, luminance) + noiseFloor;
                var cb = cbTable[s[at + 1] & 0xFF] * scale;
                var cr = crTable[s[at + 2] & 0xFF] * scale;
                float resR;
                float resG;
                float resB;
                if (csrPresent) {
                    resR = csr[1] * cb + csr[2] * cr;
                    resG = csr[4] * cb + csr[5] * cr;
                    resB = csr[7] * cb + csr[8] * cr;
                } else {
                    resR = 1.402f * cr;
                    resG = -0.34414f * cb - 0.71414f * cr;
                    resB = 1.772f * cb;
                }
                pixels[at] = clampNegative(scaleRatio * (rgb[0] + resR));
                pixels[at + 1] = clampNegative(scaleRatio * (rgb[1] + resG));
                pixels[at + 2] = clampNegative(scaleRatio * (rgb[2] + resB));
            }
        } else {
            for (var pixel = 0; pixel < count; pixel++) {
                var gray = b[pixel] & 0xFF;
                baseToHdr(bga, csb, gray, gray, gray, rgb);
                pixels[pixel] = ratio[s[pixel] & 0xFF] * luminance(rgb, luminance);
            }
        }
        return new Hdr(picture, jpegHdrProfile(values[Field.CST.ordinal()], base.channels()));
    }

    /**
     * Parses the text header of a JPEG-HDR parameter segment: {@code <tag=value>} fields, a vector field holding
     * its values separated by spaces; unknown tags are skipped.
     *
     * @param header the text of the segment's header
     * @return the values by {@link Field} ordinal; vector fields absent from the header are zero, except
     * {@code riq}, which is {@code null}
     */
    private static float[][] parseHeader(String header) throws MediaException.Malformed {
        var fields = Field.values();
        var values = new float[fields.length][];
        var parsed = new boolean[fields.length];
        for (var field : fields) {
            values[field.ordinal()] = new float[field.count];
        }
        values[Field.CF.ordinal()][0] = -1;
        var position = 0;
        var length = header.length();
        while (position < length) {
            if (header.charAt(position++) != '<') {
                throw new MediaException.Malformed("the JPEG-HDR header is inconsistent");
            }
            var tagStart = position;
            var terminator = '\0';
            while (position < length) {
                terminator = header.charAt(position++);
                if (terminator == '=' || terminator == ' ' || terminator == '>') {
                    break;
                }
            }
            if (terminator != '=' && terminator != ' ' && terminator != '>') {
                throw new MediaException.Malformed("the JPEG-HDR header ends inside a tag");
            }
            if (terminator == '>') {
                continue;
            }
            var tag = header.substring(tagStart, position - 1);
            Field field = null;
            for (var candidate : fields) {
                if (candidate.tag.equals(tag)) {
                    field = candidate;
                }
            }
            if (field == Field.CKB) {
                // the checksum: four characters and the closing bracket
                position = Math.min(length, position + 5);
                continue;
            }
            if (field == null) {
                var close = header.indexOf('>', position);
                position = close < 0 ? length : close + 1;
                continue;
            }
            var close = header.indexOf('>', position);
            if (close < 0) {
                throw new MediaException.Malformed("the JPEG-HDR header field " + tag + " is not closed");
            }
            var text = header.substring(position, close);
            position = close + 1;
            var tokens = field.count == 1 ? new String[]{text} : text.split(" ", -1);
            if (tokens.length != field.count) {
                throw new MediaException.Malformed("the JPEG-HDR header field " + tag + " must hold " + field.count
                        + " values");
            }
            for (var index = 0; index < field.count; index++) {
                if (!tokens[index].isEmpty()) {
                    values[field.ordinal()][index] = number(tokens[index], tag);
                }
            }
            parsed[field.ordinal()] = true;
        }
        for (var field : fields) {
            if (field.required && !parsed[field.ordinal()]) {
                throw new MediaException.Malformed("the JPEG-HDR header has no " + field.tag + " field");
            }
        }
        if (!parsed[Field.RIQ.ordinal()]) {
            values[Field.RIQ.ordinal()] = null;
        }
        return values;
    }

    /**
     * Parses a number of a JPEG-HDR header field.
     *
     * @param text the number, in the {@code %f} or {@code %e} form
     * @param tag the field, named in the failure message
     * @return the value
     */
    private static float number(String text, String tag) throws MediaException.Malformed {
        for (var index = 0; index < text.length(); index++) {
            var c = text.charAt(index);
            if (!(c >= '0' && c <= '9' || c == '.' || c == '-' || c == '+' || c == 'e' || c == 'E')) {
                throw new MediaException.Malformed("the JPEG-HDR header field " + tag + " holds " + text);
            }
        }
        try {
            return Float.parseFloat(text);
        } catch (NumberFormatException exception) {
            throw new MediaException.Malformed("the JPEG-HDR header field " + tag + " holds " + text);
        }
    }

    /**
     * {@return whether every value is zero to the precision of the header}
     */
    private static boolean zero(float[] values) {
        for (var value : values) {
            if (Math.abs(value) > MIN_FLOAT) {
                return false;
            }
        }
        return true;
    }

    /**
     * Inverts a 3x3 matrix whose determinant is at least {@code 1e-6}, as the JPEG-HDR reference does.
     *
     * @param matrix the matrix in row-major order
     * @return the inverse, or {@code null} when the determinant is smaller
     */
    private static float[] invert(float[] matrix) {
        var t1 = matrix[4] * matrix[8] - matrix[5] * matrix[7];
        var t2 = matrix[5] * matrix[6] - matrix[3] * matrix[8];
        var t3 = matrix[3] * matrix[7] - matrix[4] * matrix[6];
        var determinant = matrix[0] * t1 + matrix[1] * t2 + matrix[2] * t3;
        if (determinant < 0.000001f) {
            return null;
        }
        var inverse = 1.0f / determinant;
        return new float[]{
                t1 * inverse,
                (matrix[2] * matrix[7] - matrix[1] * matrix[8]) * inverse,
                (matrix[1] * matrix[5] - matrix[2] * matrix[4]) * inverse,
                t2 * inverse,
                (matrix[0] * matrix[8] - matrix[6] * matrix[2]) * inverse,
                (matrix[2] * matrix[3] - matrix[0] * matrix[5]) * inverse,
                t3 * inverse,
                (matrix[1] * matrix[6] - matrix[0] * matrix[7]) * inverse,
                (matrix[0] * matrix[4] - matrix[1] * matrix[3]) * inverse
        };
    }

    /**
     * Linearizes a JPEG-HDR base pixel with the {@code bga} table and maps it with the {@code csb} matrix.
     */
    private static void baseToHdr(float[] bga, float[] csb, int red, int green, int blue, float[] out) {
        var r = bga[red];
        var g = bga[green];
        var b = bga[blue];
        out[0] = csb[0] * r + csb[1] * g + csb[2] * b;
        out[1] = csb[3] * r + csb[4] * g + csb[5] * b;
        out[2] = csb[6] * r + csb[7] * g + csb[8] * b;
    }

    /**
     * {@return the luminance of a linear pixel, by the first row of the inverse {@code csr} matrix or by the BT.601
     * weights, at least {@link #MIN_LUMINANCE}}
     */
    private static float luminance(float[] rgb, float[] coefficients) {
        float value;
        if (coefficients != null) {
            value = coefficients[0] * rgb[0] + coefficients[1] * rgb[1] + coefficients[2] * rgb[2];
        } else {
            value = 0.299f * rgb[0] + 0.587f * rgb[1] + 0.114f * rgb[2];
        }
        return value >= MIN_LUMINANCE ? value : MIN_LUMINANCE;
    }

    /**
     * {@return the value, or zero when it is negative}
     */
    private static float clampNegative(float value) {
        return value < 0.f ? 0.f : value;
    }

    /**
     * Returns the color space of a JPEG-HDR image: the RGB primaries and white point the {@code cst} matrix (linear
     * HDR RGB to XYZ) gives, or linear BT.709 without one.
     *
     * @param cst the matrix in row-major order, zero when absent
     * @param channels the number of channels
     * @return the profile
     */
    private static ColorProfile jpegHdrProfile(float[] cst, int channels) {
        if (channels == 1) {
            return ColorProfile.gray(1.0);
        }
        if (!zero(cst)) {
            var primaries = new Chromaticity[4];
            for (var column = 0; column < 4; column++) {
                double x = 0;
                double y = 0;
                double z = 0;
                for (var c = 0; c < 3; c++) {
                    if (column == c || column == 3) {
                        x += cst[c];
                        y += cst[3 + c];
                        z += cst[6 + c];
                    }
                }
                var sum = x + y + z;
                if (!(sum > 0 && sum < Double.POSITIVE_INFINITY && x >= 0 && y >= 0)) {
                    return linearRgb();
                }
                primaries[column] = new Chromaticity(x / sum, y / sum);
            }
            try {
                return ColorProfile.rgb(primaries[0], primaries[1], primaries[2], primaries[3], 1.0);
            } catch (IllegalArgumentException exception) {
                return linearRgb();
            }
        }
        return linearRgb();
    }

    /**
     * {@return the linear-light profile of the BT.709 primaries and the D65 white}
     */
    private static ColorProfile linearRgb() {
        return ColorProfile.rgb(new Chromaticity(0.64, 0.33), new Chromaticity(0.30, 0.60),
                new Chromaticity(0.15, 0.06), new Chromaticity(0.3127, 0.3290), 1.0);
    }

    /**
     * Decodes a JPEG XT profile B (ISO/IEC 18477-7) file.
     *
     * @param data the file
     * @param boxes the parts of its boxes
     * @param scanData the index of the first scan's entropy-coded data
     * @param limits the resource bounds
     * @return the image
     */
    private static Hdr decodeProfileB(byte[] data, Map<Long, List<Part>> boxes, int scanData, MediaLimits limits)
            throws MediaException
, InterruptedException {
        var checksum = box(data, boxes, LCHK);
        if (checksum != null) {
            if (checksum.length < 4) {
                throw new MediaException.Malformed("the JPEG XT legacy checksum box is truncated");
            }
            if (read32(checksum, 0) != legacyChecksum(data, scanData)) {
                throw new MediaException.Malformed("the base layer of the JPEG XT file does not match its legacy "
                        + "checksum: it was edited without its extension layers");
            }
        }
        var specification = box(data, boxes, SPEC);
        if (specification == null) {
            throw new MediaException.Malformed("the JPEG XT file has no merging specification box");
        }
        var curves = new Curve[16];
        var lastE = 0;
        float[] baseMatrix = null;
        float[] residualMatrix = null;
        var xyz = false;
        int[] lpts = null;
        int[] dpts = null;
        int[] rpts = null;
        int[] ocon = null;
        var at = 0;
        while (at < specification.length) {
            if (at + 8 > specification.length) {
                throw new MediaException.Malformed("a JPEG XT merging specification box is truncated");
            }
            var boxLength = Integer.toUnsignedLong(read32(specification, at));
            var type = read32(specification, at + 4);
            if (boxLength < 8 || at + boxLength > specification.length) {
                throw new MediaException.Malformed("a box of a JPEG XT merging specification box has an invalid length");
            }
            var payload = at + 8;
            var size = (int) boxLength - 8;
            if (type == CURV) {
                need(size, 18, "CURV");
                var mt = specification[payload] & 0xFF;
                var e = (specification[payload + 1] & 0xFF) >> 4;
                curves[mt >> 4] = new Curve(e, readFloat(specification, payload + 2), readFloat(specification,
                        payload + 6), readFloat(specification, payload + 10));
                lastE = e;
            } else if (type == FTRX) {
                need(size, 37, "FTRX");
                var mt = specification[payload] & 0xFF;
                var matrix = new float[9];
                for (var index = 0; index < 9; index++) {
                    matrix[index] = readFloat(specification, payload + 1 + 4 * index);
                }
                xyz = true;
                if ((mt >> 4) == 0 && (mt & 0x0F) == 7) {
                    baseMatrix = matrix;
                } else if ((mt >> 4) == 0 && (mt & 0x0F) == 8) {
                    residualMatrix = matrix;
                }
            } else if (type == LPTS || type == DPTS || type == RPTS) {
                need(size, 2, "point transformation");
                var b0 = specification[payload] & 0xFF;
                var b1 = specification[payload + 1] & 0xFF;
                var indices = new int[]{b0 >> 4, b0 & 0x0F, b1 >> 4};
                if (type == LPTS) {
                    lpts = indices;
                } else if (type == DPTS) {
                    dpts = indices;
                } else {
                    rpts = indices;
                }
            } else if (type == OCON) {
                need(size, 3, "OCON");
                ocon = new int[]{(specification[payload + 1] & 0xFF) >> 4};
            }
            at += (int) boxLength;
        }
        if (lpts == null || dpts == null || rpts == null || ocon == null) {
            throw new MediaException.Malformed("the JPEG XT merging specification box lacks a point transformation "
                    + "or the output conversion");
        }
        if (xyz && baseMatrix == null) {
            throw new MediaException.Malformed("the JPEG XT merging specification box has no base matrix");
        }
        var residualImage = box(data, boxes, RESI);
        if (residualImage == null) {
            throw new MediaException.Malformed("the JPEG XT file has no residual box");
        }
        var base = layer(data, 0, data.length, true, limits);
        var residual = layer(residualImage, 0, residualImage.length, true, limits);
        var picture = output(base, residual, limits);
        var channels = base.channels();
        var exposureCurve = curve(curves, ocon[0]);
        var exposure = exposureCurve.p3() != 0 ? exposureCurve.p3() : 1.0f;
        var epsilon = curve(curves, rpts[0]).p3();
        var linear = curve(curves, lpts[0]);
        var p1 = linear.p1();
        var p2 = linear.p2();
        var p3 = linear.p3();
        var gamma = curve(curves, dpts[0]).p3();
        var minimum = new float[channels];
        var maximum = new float[channels];
        for (var channel = 0; channel < channels; channel++) {
            var range = curve(curves, dpts[channel]);
            minimum[channel] = range.p1();
            maximum[channel] = range.p2();
        }
        var divisor = 256f - lastE;
        var low = p1 > 0 ? (float) StrictMath.pow((p1 + p3) / (1.0f + p3), p2) : 0;
        var b = base.samples();
        var r = residual.samples();
        var pixels = picture.pixels();
        var baseValue = new float[3];
        var residualValue = new float[3];
        var count = base.width() * base.height() * channels;
        for (var at0 = 0; at0 < count; at0 += channels) {
            for (var channel = 0; channel < channels; channel++) {
                var value = (b[at0 + channel] & 0xFF) / divisor;
                if (p1 > 0) {
                    value = value >= p1 ? (float) StrictMath.pow((value + p3) / (1.0f + p3), p2) : low * value / p1;
                } else {
                    value = (float) StrictMath.pow((value + p3) / (1.0f + p3), p2);
                }
                baseValue[channel] = value;
                var scaled = (float) StrictMath.pow((r[at0 + channel] & 0xFF) / divisor, gamma);
                residualValue[channel] = scaled * (maximum[channel] - minimum[channel]) + minimum[channel];
            }
            if (channels == 3 && xyz) {
                multiply(baseMatrix, baseValue);
                if (residualMatrix != null) {
                    multiply(residualMatrix, residualValue);
                }
            }
            for (var channel = 0; channel < channels; channel++) {
                pixels[at0 + channel] = (baseValue[channel] * (1.0f / (residualValue[channel] + epsilon)))
                        * exposure;
            }
        }
        ColorProfile profile;
        if (channels == 1) {
            profile = ColorProfile.gray(1.0);
        } else if (xyz) {
            profile = ColorProfile.xyz();
        } else {
            profile = linearRgb();
        }
        return new Hdr(picture, profile);
    }

    /**
     * Checks the length of a box of a merging specification box.
     */
    private static void need(int size, int needed, String what) throws MediaException.Malformed {
        if (size < needed) {
            throw new MediaException.Malformed("a JPEG XT " + what + " box is truncated");
        }
    }

    /**
     * {@return the curve of an index, which the merging specification box must define}
     */
    private static Curve curve(Curve[] curves, int index) throws MediaException.Malformed {
        var curve = curves[index];
        if (curve == null) {
            throw new MediaException.Malformed("the JPEG XT merging specification box refers to undefined curve "
                    + index);
        }
        return curve;
    }

    /**
     * Multiplies a vector by a 3x3 matrix in place.
     */
    private static void multiply(float[] matrix, float[] vector) {
        var x = matrix[0] * vector[0] + matrix[1] * vector[1] + matrix[2] * vector[2];
        var y = matrix[3] * vector[0] + matrix[4] * vector[1] + matrix[5] * vector[2];
        var z = matrix[6] * vector[0] + matrix[7] * vector[1] + matrix[8] * vector[2];
        vector[0] = x;
        vector[1] = y;
        vector[2] = z;
    }

    /**
     * Computes the legacy checksum of a file: the Fletcher-16 checksum (modulo 255) of the bytes after the first
     * scan header, without the EOI marker that ends the file.
     *
     * @param data the file
     * @param scanData the index of the first scan's entropy-coded data
     * @return the checksum, {@code sum2 << 8 | sum1}
     */
    private static int legacyChecksum(byte[] data, int scanData) {
        var end = data.length;
        if (end >= 2 && (data[end - 2] & 0xFF) == 0xFF && (data[end - 1] & 0xFF) == 0xD9) {
            end -= 2;
        }
        var sum1 = 0;
        var sum2 = 0;
        for (var index = scanData; index < end; index++) {
            sum1 = (sum1 + (data[index] & 0xFF)) % 255;
            sum2 = (sum2 + sum1) % 255;
        }
        return sum2 << 8 | sum1;
    }

    /**
     * {@return the big-endian 32-bit value at an index}
     */
    private static int read32(byte[] data, int at) {
        return (data[at] & 0xFF) << 24 | (data[at + 1] & 0xFF) << 16 | (data[at + 2] & 0xFF) << 8
                | (data[at + 3] & 0xFF);
    }

    /**
     * {@return the big-endian IEEE 754 single at an index}
     */
    private static float readFloat(byte[] data, int at) {
        return Float.intBitsToFloat(read32(data, at));
    }

    /**
     * {@return a four-character box type as an integer}
     */
    private static int type(String name) {
        var bytes = name.getBytes(StandardCharsets.ISO_8859_1);
        return read32(bytes, 0);
    }
}
